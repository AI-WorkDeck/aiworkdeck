// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sensitive;

import com.checkba.model.SensitiveType;
import java.util.*;
import java.util.regex.*;

/** Request-scoped, offline recognizer. All spans refer to the original text, never to earlier replacements. */
public final class SensitiveTextEngine {
    /** code: the matched type (null for restore edits), so a Word redaction can re-mint a part, see {@link #partReplacement}. */
    public record Edit(int start, int end, String replacement, String code) {
        public Edit(int start, int end, String replacement) { this(start, end, replacement, null); }
    }
    private record Hit(int start, int end, String code, String value) {}
    public static final Pattern TOKEN = Pattern.compile("\\[\\[[^\\[\\]\\r\\n]{1,80}_[0-9a-f]{12}\\]\\]");
    private static final Pattern ENGLISH_COMPANY = Pattern.compile("(?<![A-Za-z0-9])(?:[A-Z][A-Za-z0-9&'-]*[ \\t]+){1,7}(?:Co\\.,?\\h*Ltd\\.?|Ltd\\.?|Limited|Inc\\.?|Corporation|LLC)(?![A-Za-z0-9])");
    private static final Pattern SHORT_FORM = Pattern.compile("\\h*[（(][^（）()\\r\\n]{0,40}?(?:简称|[下合]称)\\h*[:：]?([^（）()\\r\\n]{2,40})[）)]");
    // 「甲方」「上市公司」「标的资产」 name a role: a short form of the company is made of characters of its full name.
    private static final Pattern GENERIC = Pattern.compile("股份|有限|责任|公司|集团|控股|企业|合伙|科技|实业|贸易|产品|工程|建设|投资|发展|银行|平台|中国|分|子|总");
    private static final Pattern PLACE = Pattern.compile("^(?:\\p{IsHan}{1,5}?(?:省|自治区|市|区|县)(?=\\p{IsHan}{4})){1,3}");
    private static final Pattern BROKEN = Pattern.compile("[\\p{IsHan}][ \\u3000]{0,4}\\n{0,2}(?<=[ \\u3000\\n])[\\p{IsHan}]");
    private final Set<String> strategies;
    private final Set<String> excluded;
    private final Map<String, String> known = new LinkedHashMap<>();
    private final Map<String, String> valueTokens = new LinkedHashMap<>();
    private final Map<String, String> recovery = new LinkedHashMap<>();
    /** Request-scoped terms actually replaced in this round; never logged or persisted (dev-board#2801). */
    private final Set<String> replacedValues = new LinkedHashSet<>();
    private final Map<String, Integer> counts = new LinkedHashMap<>();
    /** 形似但校验失败的号码候选（按类型计数）：不处理，但要让用户看见（dev-board C2）。 */
    private final Map<String, Integer> suspects = new LinkedHashMap<>();
    /** 同一批疑似号码的原值（去重，原值 → 类型），只回给本机预览，供「仍然遮蔽」（dev-board#1713 #96）。 */
    private final Map<String, String> suspectValues = new LinkedHashMap<>();
    /** Recognized names that are ordinary words as well and stay readable somewhere (value → type). */
    private final Map<String, String> namesToCheck = new LinkedHashMap<>();
    private final boolean reversible;
    private String scope = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    /** Project mapping (dev-board#1897): reuse its placeholders, append new entities to it. */
    private final SensitiveMapping mapping;
    private final Set<String> documentTokens = new HashSet<>();

    public SensitiveTextEngine(List<String> strategies, boolean reversible, List<String> custom, List<String> excluded) {
        this(strategies, reversible, custom, excluded, null);
    }

    public SensitiveTextEngine(List<String> strategies, boolean reversible, List<String> custom, List<String> excluded,
                               SensitiveMapping mapping) {
        this.strategies = new HashSet<>(strategies);
        this.reversible = reversible;
        this.excluded = new HashSet<>(excluded);
        // A term the user listed as sensitive wins over the keep list (patrol 1205-2250): the keep list is
        // for false positives of automatic detection, and silently keeping an explicit term leaks it.
        this.excluded.removeAll(custom);
        this.mapping = mapping;
        custom.forEach(value -> known.put(value, "CUSTOM"));
        // Every text the project mapping knows is redacted again in every mode (tokens, masks, PDF
        // black boxes), even when this round's strategies would not detect it on their own.
        if (mapping != null) mapping.knownValues().forEach(known::putIfAbsent);
    }

    public void learn(String fullText) {
        Matcher existing = TOKEN.matcher(fullText);
        while (existing.find()) documentTokens.add(existing.group());
        while ((mapping == null || !reversible) && fullText.contains("_" + scope + "]]")) {
            scope = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        for (Hit hit : detect(fullText, new ArrayList<>(), new ArrayList<>())) {
            if (Set.of("CHINESE_NAME", "COMPANY").contains(hit.code) && !excluded.contains(hit.value)) {
                known.putIfAbsent(hit.value.replace("\n", ""), hit.code);
            }
            if (hit.code.equals("COMPANY")) learnShortForm(fullText, hit);
        }
        if (strategies.contains("CHINESE_NAME")) learnLists(fullText);
    }

    /** Names in a list with a recognized one: 「赵积清、邢越、潘毅华」. */
    private void learnLists(String fullText) {
        String recognized = normalizeRadicals(fullText);
        BitSet protectedText = ChineseNameRecognizer.protectedRanges(recognized);
        for (var name : List.copyOf(known.entrySet())) {
            if (!name.getValue().equals("CHINESE_NAME") || ChineseNameRecognizer.isAmbiguous(name.getKey())) continue;
            for (int at = fullText.indexOf(name.getKey()); at >= 0; at = fullText.indexOf(name.getKey(), at + 1)) {
                for (var other : ChineseNameRecognizer.listed(recognized, at, at + name.getKey().length(), protectedText)) {
                    String value = fullText.substring(other.start(), other.end());
                    if (!excluded.contains(value) && !known.containsKey(value.substring(0, 2))) known.putIfAbsent(value, "CHINESE_NAME");
                }
            }
        }
    }

    /** The text without up to four blanks and two line ends between two Chinese characters; at[i] is the place of its character i. */
    private static String withoutGaps(String text, int[] at) {
        StringBuilder joined = new StringBuilder(text.length());
        Matcher gap = BROKEN.matcher(text);
        int from = 0;
        while (gap.find(from)) {
            for (int i = from; i <= gap.start(); i++) { at[joined.length()] = i; joined.append(text.charAt(i)); }
            from = gap.end() - 1;
        }
        for (int i = from; i < text.length(); i++) { at[joined.length()] = i; joined.append(text.charAt(i)); }
        return joined.toString();
    }

    private static boolean isShortFormOf(String value, String company) {
        if (GENERIC.matcher(value).replaceAll("").length() < 2) return false;
        String name = value.endsWith("公司") && !company.contains(value) ? value.substring(0, value.length() - 2) : value;
        int from = 0;
        for (char c : name.toCharArray()) {
            from = company.indexOf(c, from) + 1;
            if (from == 0) return false;
        }
        return true;
    }

    /** 「北京星河科技有限公司（以下简称“星河”）」: the short form the document defines itself. */
    private void learnShortForm(String text, Hit company) {
        Matcher defined = SHORT_FORM.matcher(text).region(company.end, text.length());
        if (!defined.lookingAt()) return;
        for (String part : defined.group(1).split("[、,，/]|或者?|和")) {
            String value = part.replaceAll("^\\s*(?:以下)?(?:简称|[下合]称)[:：]?|[“”\"「」『』‘’\\s]|^为", "");
            if (value.matches("[\\p{IsHan}A-Za-z0-9]{2,12}") && isShortFormOf(value, company.value) && !excluded.contains(value)) {
                known.putIfAbsent(value, "COMPANY");
            }
        }
    }

    /**
     * @param failedVerification 形似但校验失败的号码候选收集器（不关心时给一次性空表）。
     *                 校验不过的号本来就不是有效号码，不能改正文，但静默丢弃会让用户
     *                 以为文件里没有这类信息——所以单独返回而不是丢掉。
     * @param toCheck  names that are ordinary words as well; shown for checking, not replaced
     */
    private List<Hit> detect(String text, List<Hit> failedVerification, List<Hit> toCheck) {
        List<Hit> hits = new ArrayList<>();
        String recognized = normalizeRadicals(text);
        if (strategies.contains("CHINESE_NAME")) {
            List<ChineseNameRecognizer.Span> doubtful = new ArrayList<>();
            BitSet protectedText = ChineseNameRecognizer.protectedRanges(recognized);
            for (var span : ChineseNameRecognizer.find(recognized, protectedText, doubtful)) {
                String value = text.substring(span.start(), span.end());
                if (!excluded.contains(value)) hits.add(new Hit(span.start(), span.end(), "CHINESE_NAME", value));
            }
            for (var span : doubtful) toCheck.add(new Hit(span.start(), span.end(), "CHINESE_NAME", text.substring(span.start(), span.end())));
        }
        if (strategies.contains("ADDRESS")) {
            for (var span : ChineseAddressRecognizer.find(recognized)) {
                String value = text.substring(span.start(), span.end());
                if (!excluded.contains(value)) hits.add(new Hit(span.start(), span.end(), "ADDRESS", value));
            }
        }
        for (SensitiveType type : SensitiveType.values()) {
            if (!type.isAutoDetect() || !strategies.contains(type.getCode())) continue;
            if (type == SensitiveType.CHINESE_NAME || type == SensitiveType.ADDRESS) continue; // Context rules return just the name span.
            Matcher matcher = type.getPattern().matcher(text);
            while (matcher.find()) {
                int start = matcher.start(), end = matcher.end();
                if (Set.of("CHINESE_NAME", "PASSWORD", "ADDRESS").contains(type.getCode())) {
                    start = matcher.start("value"); end = matcher.end("value");
                }
                if (type == SensitiveType.COMPANY) {
                    // Strip syntactic introductions, not arbitrary surname-like Chinese fragments.
                    start += ChineseNameRecognizer.organizationStart(text.substring(start, end));
                    String candidate = text.substring(start, end);
                    Matcher prefix = Pattern.compile("^(?:(?:本合同|本协议|该合同)?由|(?:原告|被告|甲方|乙方|丙方|公司名称|企业名称)|与|及|向|委托|系)").matcher(candidate);
                    while (prefix.find()) {
                        start += prefix.end(); candidate = text.substring(start, end); prefix.reset(candidate);
                    }
                    if (candidate.length() < 6) continue;
                }
                String value = text.substring(start, end);
                if (excluded.contains(value)) continue;
                if (type.isPlausible(value)) {
                    hits.add(new Hit(start, end, type.getCode(), value));
                } else if (type.reportsFailedVerification()) {
                    failedVerification.add(new Hit(start, end, type.getCode(), value));
                }
            }
        }
        if (strategies.contains("COMPANY")) {
            Matcher matcher = ENGLISH_COMPANY.matcher(text);
            while (matcher.find()) if (!excluded.contains(matcher.group())) {
                hits.add(new Hit(matcher.start(), matcher.end(), "COMPANY", matcher.group()));
            }
        }
        return hits;
    }

    // Some PDF fonts extract ordinary-looking Han characters as compatibility
    // radicals. Normalize only one-character equivalents so original offsets,
    // exclusions, custom terms and recovery values remain untouched.
    private static String normalizeRadicals(String text) {
        StringBuilder result = new StringBuilder(text);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '\u2e80' || c > '\u2fdf') continue;
            String normalized = java.text.Normalizer.normalize(String.valueOf(c), java.text.Normalizer.Form.NFKC);
            if (normalized.length() == 1) result.setCharAt(i, normalized.charAt(0));
        }
        return result.toString();
    }

    public List<Edit> edits(String text) {
        List<Hit> suspectHits = new ArrayList<>();
        List<Hit> toCheck = new ArrayList<>();
        List<Hit> hits = detect(text, suspectHits, toCheck);
        String recognized = normalizeRadicals(text);
        BitSet protectedNames = strategies.contains("CHINESE_NAME") ? ChineseNameRecognizer.protectedRanges(recognized) : new BitSet();
        // A learned short name must not replace part of a longer preserved name.
        for (String value : excluded) {
            if (value.isEmpty()) continue;
            int from = 0, at;
            while ((at = text.indexOf(value, from)) >= 0) {
                protectedNames.set(at, at + value.length());
                from = at + value.length();
            }
        }
        known.forEach((value, code) -> {
            int from = 0, at;
            while ((at = text.indexOf(value, from)) >= 0) {
                int end = at + value.length();
                boolean word = !code.equals("CUSTOM") && ChineseNameRecognizer.isAmbiguous(value);
                if (excluded.contains(value)) {
                    // the user asked to keep it
                } else if (code.equals("CHINESE_NAME") ? word
                        // 「步步高升。」: in the middle of a phrase it is the ordinary word.
                        ? (at == 0 || ChineseNameRecognizer.hasTitle(recognized, end) || Character.UnicodeScript.of(text.charAt(at - 1)) != Character.UnicodeScript.HAN)
                                && ChineseNameRecognizer.allowsOccurrence(recognized, at, end, protectedNames)
                        : ChineseNameRecognizer.allowsKnown(recognized, at, end, protectedNames) : !word) {
                    // 张三 inside 「张三丰的材料」 belongs to another name; hide that one whole.
                    boolean longer = code.equals("CHINESE_NAME") && value.length() == 2 && ChineseNameRecognizer.runsOn(recognized, end)
                            && ChineseNameRecognizer.endsCleanlyLater(recognized, at, end, protectedNames);
                    hits.add(new Hit(at, longer ? end + 1 : end, code, longer ? text.substring(at, end + 1) : value));
                } else if (word) {
                    toCheck.add(new Hit(at, end, code, value));
                }
                from = at + value.length();
            }
        });
        // A PDF line may break inside a name (「周镇\n科先生」), and tables stretch short names (「林 斌」):
        // look for the names once more in the text without these gaps.
        if (BROKEN.matcher(text).find()) {
            int[] at = new int[text.length() + 1];
            String joined = withoutGaps(text, at);
            known.forEach((value, code) -> {
                if (!code.equals("CHINESE_NAME") || excluded.contains(value)) return;
                for (int i = joined.indexOf(value); i >= 0; i = joined.indexOf(value, i + 1)) {
                    int start = at[i], end = at[i + value.length() - 1] + 1;
                    if (end - start > value.length() && ChineseNameRecognizer.allowsBroken(recognized, start, end, value.length(), protectedNames)) {
                        hits.add(new Hit(start, end, code, text.substring(start, end)));
                    }
                }
            });
        }
        if (strategies.contains("CHINESE_NAME")) {
            List<ChineseNameRecognizer.Span> doubtful = new ArrayList<>();
            var unclear = ChineseNameRecognizer.unclearEnds(recognized, protectedNames, doubtful);
            for (var span : doubtful) toCheck.add(new Hit(span.start(), span.end(), "CHINESE_NAME", text.substring(span.start(), span.end())));
            for (var span : unclear) {
                String value = text.substring(span.start(), span.end());
                if (!excluded.contains(value) && hits.stream().noneMatch(h -> h.start < span.end() && span.start() < h.end)) {
                    hits.add(new Hit(span.start(), span.end(), "CHINESE_NAME", value));
                }
            }
        }
        // Custom overrides first, then longer entities (company before fragments / overlapping numeric rules).
        // Exception (dev-board#1713 #95): an entity that fully contains a custom word and only
        // touches custom words it contains goes before them, so 「华晟」 does not cut
        // 「深圳华晟科技有限公司」 apart. A partial overlap still lets the custom word win.
        Set<Hit> wrapping = new HashSet<>();
        for (Hit hit : hits) {
            if (hit.code.equals("CUSTOM")) continue;
            boolean contains = false, crosses = false;
            for (Hit custom : hits) {
                if (!custom.code.equals("CUSTOM") || custom.end <= hit.start || custom.start >= hit.end) continue;
                if (hit.start <= custom.start && custom.end <= hit.end && hit.end - hit.start > custom.end - custom.start) contains = true;
                else crosses = true;
            }
            if (contains && !crosses) wrapping.add(hit);
        }
        hits.sort(Comparator.<Hit>comparingInt(h -> wrapping.contains(h) ? 0 : h.code.equals("CUSTOM") ? 1 : 2)
                .thenComparing(Comparator.comparingInt((Hit h) -> h.end - h.start).reversed())
                .thenComparingInt(Hit::start).thenComparing(Hit::code));
        BitSet occupied = new BitSet(text.length());
        Matcher token = TOKEN.matcher(text);
        while (token.find()) occupied.set(token.start(), token.end());
        List<Hit> accepted = new ArrayList<>();
        for (Hit hit : hits) {
            int next = occupied.nextSetBit(hit.start);
            if (next >= 0 && next < hit.end) continue;
            occupied.set(hit.start, hit.end);
            accepted.add(hit);
        }
        // 已经替换掉的位置（含原有编号）不再报「疑似」：同一段数字被别的规则处理过，
        // 再提示一遍只会让用户以为还有漏网的。
        Set<String> reported = new HashSet<>();
        for (Hit suspect : suspectHits) {
            int next = occupied.nextSetBit(suspect.start);
            if (next >= 0 && next < suspect.end) continue;
            if (!reported.add(suspect.start + ":" + suspect.end)) continue;
            suspects.merge(suspect.code, 1, Integer::sum);
            suspectValues.putIfAbsent(suspect.value, suspect.code);
        }
        for (Hit hit : toCheck) {
            int next = occupied.nextSetBit(hit.start);
            if (!excluded.contains(hit.value) && (next < 0 || next >= hit.end)) namesToCheck.putIfAbsent(hit.value, hit.code);
        }
        accepted.sort(Comparator.comparingInt(Hit::start));
        List<Edit> edits = new ArrayList<>();
        for (Hit hit : accepted) {
            edits.add(new Edit(hit.start, hit.end, replacementFor(hit.code, hit.value), hit.code));
            counts.merge(hit.code, 1, Integer::sum);
        }
        return edits;
    }

    private String replacementFor(String code, String value) {
        if (value != null && !value.isEmpty()) replacedValues.add(value);
        SensitiveType type = SensitiveType.fromCode(code);
        String label = label(code, value);
        if (reversible && mapping != null) {
            // tokenFor is exact: a token always restores to precisely the text it replaced.
            return valueTokens.computeIfAbsent(value, v -> {
                String key = mapping.tokenFor(v).orElseGet(() -> mapping.add(v, code, label, documentTokens));
                recovery.put(key, v);
                return key;
            });
        }
        if (reversible) {
            return valueTokens.computeIfAbsent(value, v -> {
                String key = "[[" + label + (valueTokens.size() + 1) + "_" + scope + "]]";
                recovery.put(key, v);
                return key;
            });
        }
        return type == null ? "*".repeat(value.length()) : type.mask(value);
    }

    /**
     * Replacement for one part of a hit that crosses a Word tracked-change edge: each part is replaced
     * inside its own revision, so the part gets a placeholder (or mask) of its own that restores to
     * exactly that part. Counts are not changed: it is still one hit.
     */
    public String partReplacement(Edit edit, String part) {
        return replacementFor(edit.code(), part);
    }

    /** Placeholder label: type label, the kept administrative levels for addresses, 「自定义」 otherwise. */
    static String label(String code, String value) {
        SensitiveType type = SensitiveType.fromCode(code);
        return type == null ? "自定义" : type == SensitiveType.ADDRESS ? type.mask(value) : type.getLabel();
    }

    public boolean accepts(String code, String value) { return strategies.contains(code) && !excluded.contains(value); }

    /**
     * Whether a file name still tells a hidden name once its edits are made (dev-board#2801): a lawyer
     * writes 「青禾合同」 where the document says 「青禾示例有限公司」. Two characters in a row from the start of
     * the company name are enough. Too careful is fine here: it only costs the copy its name.
     */
    public boolean leavesPartOfAName(String fileName, List<Edit> edits) {
        StringBuilder open = new StringBuilder(fileName);
        for (Edit edit : edits) for (int i = edit.start(); i < edit.end(); i++) open.setCharAt(i, '\n');
        String rest = open.toString();
        for (var name : known.entrySet()) {
            if (excluded.contains(name.getKey())) continue;
            if (rest.contains(name.getKey())) return true;
            if (!name.getValue().equals("COMPANY")) continue;
            String company = PLACE.matcher(name.getKey()).replaceFirst("");
            if (Character.UnicodeScript.of(company.charAt(0)) != Character.UnicodeScript.HAN) {
                String word = company.split("[^A-Za-z0-9&'-]", 2)[0];
                if (word.length() > 3 && !excluded.contains(word) && rest.toLowerCase(Locale.ROOT).contains(word.toLowerCase(Locale.ROOT))) return true;
                continue;
            }
            String own = GENERIC.matcher(company).replaceAll("\n").strip().split("\n", 2)[0];
            for (int i = 0; i + 2 <= Math.min(4, own.length()); i++) {
                String part = own.substring(i, i + 2);
                if (!excluded.contains(part) && rest.contains(part)) return true;
            }
        }
        return false;
    }

    /**
     * Whether a matter or folder name contains any term replaced in this round (dev-board#2801).
     * Checked in memory only; replaced terms are never logged or written to disk.
     */
    public boolean mentionsReplaced(String label) {
        if (label == null || label.isBlank() || replacedValues.isEmpty()) return false;
        String lower = label.toLowerCase(Locale.ROOT);
        for (String value : replacedValues) {
            if (value.isEmpty()) continue;
            if (label.contains(value) || (value.length() >= 3 && lower.contains(value.toLowerCase(Locale.ROOT)))) return true;
        }
        return false;
    }

    public String apply(String text) { return apply(text, edits(text)); }
    public Map<String, String> recovery() { return Map.copyOf(recovery); }
    public Map<String, Integer> counts() { return Map.copyOf(counts); }
    public Map<String, Integer> suspects() { return Map.copyOf(suspects); }
    public Set<String> namesToCheck() { return Collections.unmodifiableSet(namesToCheck.keySet()); }
    public List<Map<String, String>> suspectItems() {
        return java.util.stream.Stream.concat(namesToCheck.entrySet().stream(), suspectValues.entrySet().stream()).map(e -> Map.of("type", e.getValue(), "value", e.getKey())).toList();
    }

    public static String apply(String text, List<Edit> edits) {
        StringBuilder result = new StringBuilder(text);
        for (int i = edits.size() - 1; i >= 0; i--) {
            Edit edit = edits.get(i);
            result.replace(edit.start, edit.end, edit.replacement);
        }
        return result.toString();
    }

    /** One pass prevents replacing an original value that happens to contain another token. */
    /**
     * The mapping key of a placeholder: a number-origin placeholder ({@code [[手机号2#_scope]]}, see
     * SensitiveOoxml) is the same placeholder with a '#' before the scope. Every lookup goes through
     * here, so the marked form restores wherever it ends up (inside text, in Word, in PPT).
     */
    public static String canonical(String token) {
        int cut = token.length() - 15;
        return cut > 2 && token.charAt(cut - 1) == '#' ? token.substring(0, cut - 1) + token.substring(cut) : token;
    }

    public static List<Edit> restoreEdits(String text, Map<String, String> recovery) {
        List<Edit> edits = new ArrayList<>();
        Matcher matcher = TOKEN.matcher(text);
        while (matcher.find()) {
            String original = recovery.get(canonical(matcher.group()));
            if (original != null) edits.add(new Edit(matcher.start(), matcher.end(), original));
        }
        return edits;
    }
}
