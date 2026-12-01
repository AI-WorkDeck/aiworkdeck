// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sensitive;

import com.checkba.model.SensitiveType;
import com.checkba.service.LangText;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Per-project placeholder mapping shared by every redaction round (dev-board#1897).
 *
 * <p>One project keeps one token scope and a running counter, so the same text gets the same
 * placeholder in every round and new entities are appended. <b>Every token restores to exactly the
 * text it replaced</b>: originals are immutable once a token exists. Merging two entries only steers
 * future rounds — each absorbed spelling gets a variant of the kept entity's token
 * ({@code [[公司名称1-2_…]]}) that still restores to that spelling, and the absorbed tokens stay
 * restorable as {@code legacy}. The mapping only travels encrypted ({@link #encrypt}); it is never
 * part of a model request.
 */
public final class SensitiveMapping {
    public static final String PREFIX = "AWD-MAPPING-1:";
    static final int MAX_ENTRIES = 20000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TOKEN_PARTS = Pattern.compile("^\\[\\[(.+)_([0-9a-f]{12})]]$");

    /** A token and the exact text it restores to. */
    public static final class Variant {
        public String token;
        public String value;
        public Variant() {}
        Variant(String token, String value) { this.token = token; this.value = value; }
    }

    public static final class Entry {
        public String token;
        public String value;
        public String type;
        /** Other spellings of this entity, each with its own token; used for redaction and restore. */
        public List<Variant> variants = new ArrayList<>();
        /** Tokens from merged entries or imported kits: restore only. */
        public List<Variant> legacy = new ArrayList<>();

        public Entry() {}
        Entry(String token, String value, String type) { this.token = token; this.value = value; this.type = type; }
    }

    public String scope;
    public int next = 1;
    public List<Entry> entries = new ArrayList<>();

    public static SensitiveMapping create() {
        SensitiveMapping mapping = new SensitiveMapping();
        mapping.scope = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return mapping;
    }

    /** The token that redacts exactly this text in future rounds, if one was assigned. */
    public Optional<String> tokenFor(String value) {
        for (Entry entry : entries) {
            if (entry.value.equals(value)) return Optional.of(entry.token);
            for (Variant variant : entry.variants) if (variant.value.equals(value)) return Optional.of(variant.token);
        }
        return Optional.empty();
    }

    /** Exact original for any token this project ever handed out. */
    public String originalOf(String token) {
        return restoreMap().get(token);
    }

    /** Every text this project redacts in future rounds, with its type code. */
    public Map<String, String> knownValues() {
        Map<String, String> values = new LinkedHashMap<>();
        for (Entry entry : entries) {
            values.putIfAbsent(entry.value, entry.type);
            for (Variant variant : entry.variants) values.putIfAbsent(variant.value, entry.type);
        }
        return values;
    }

    /** token → exact original for primary, variant and legacy tokens. */
    public Map<String, String> restoreMap() {
        Map<String, String> map = new LinkedHashMap<>();
        for (Entry entry : entries) {
            map.put(entry.token, entry.value);
            for (Variant variant : entry.variants) map.put(variant.token, variant.value);
            for (Variant variant : entry.legacy) map.put(variant.token, variant.value);
        }
        return map;
    }

    public Set<String> allTokens() { return new HashSet<>(restoreMap().keySet()); }

    /** Labels used by these tokens (e.g. 公司名称, 自定义), for recognising damaged placeholders. */
    public static Set<String> labels(Collection<String> tokens) {
        Set<String> labels = new HashSet<>();
        for (String token : tokens) {
            Matcher m = TOKEN_PARTS.matcher(token);
            if (m.matches()) labels.add(m.group(1).replaceFirst("\\d+(?:-\\d+)?$", ""));
        }
        labels.remove("");
        return labels;
    }

    /** Appends a new entity with a fresh token; {@code taken} holds token strings already present in the document. */
    public String add(String value, String type, String label, Set<String> taken) {
        Set<String> used = allTokens();
        String token;
        do token = "[[" + label + next++ + "_" + scope + "]]";
        while (used.contains(token) || taken.contains(token));
        if (!SensitiveTextEngine.TOKEN.matcher(token).matches()) throw new IllegalArgumentException(
                LangText.of("无法为该词条生成编号", "Cannot create a placeholder for this term"));
        entries.add(new Entry(token, value, type));
        if (entries.size() > MAX_ENTRIES) throw tooMany();
        return token;
    }

    /** A term added by hand in the mapping list (redacted in every later round). */
    public String addTerm(String value) {
        String clean = term(value);
        if (knownValues().containsKey(clean)) throw new IllegalArgumentException(
                LangText.of("该词条已在映射表中：", "This term is already in the mapping list: ") + clean);
        return add(clean, "CUSTOM", SensitiveTextEngine.label("CUSTOM", clean), Set.of());
    }

    /**
     * Merge {@code absorb} into {@code keep}: future rounds redact each absorbed spelling with a variant
     * of keep's token; every absorbed token stays restorable to its own exact text.
     */
    public void merge(String keepToken, List<String> absorbTokens) {
        Entry keep = byToken(keepToken);
        if (keep == null || absorbTokens == null || absorbTokens.isEmpty()) throw invalid();
        for (String token : new LinkedHashSet<>(absorbTokens)) {
            Entry absorbed = byToken(token);
            if (absorbed == null || absorbed == keep) throw invalid();
            List<Variant> spellings = new ArrayList<>();
            spellings.add(new Variant(absorbed.token, absorbed.value));
            spellings.addAll(absorbed.variants);
            for (Variant spelling : spellings) {
                keep.variants.add(new Variant(variantToken(keep), spelling.value));
                keep.legacy.add(spelling);
            }
            keep.legacy.addAll(absorbed.legacy);
            entries.remove(absorbed);
        }
    }

    private Entry byToken(String token) {
        for (Entry entry : entries) if (entry.token.equals(token)) return entry;
        return null;
    }

    private String variantToken(Entry keep) {
        Matcher m = TOKEN_PARTS.matcher(keep.token);
        if (!m.matches()) throw invalid();
        Set<String> used = allTokens();
        for (int k = 2; ; k++) {
            String token = "[[" + m.group(1) + "-" + k + "_" + m.group(2) + "]]";
            if (!used.contains(token)) {
                if (!SensitiveTextEngine.TOKEN.matcher(token).matches()) throw invalid();
                return token;
            }
        }
    }

    /**
     * Folds a per-file recovery kit (pre-#1897 rounds) into the project mapping so its tokens restore
     * and its originals keep their old placeholder in later rounds. Returns how many tokens were new.
     */
    public int importKit(Map<String, String> kit) {
        Set<String> known = allTokens();
        int added = 0;
        for (var item : kit.entrySet()) {
            if (known.contains(item.getKey())) continue;
            Entry owner = null;
            for (Entry entry : entries) {
                if (entry.value.equals(item.getValue()) || entry.variants.stream().anyMatch(v -> v.value.equals(item.getValue()))) owner = entry;
            }
            if (owner != null) owner.legacy.add(new Variant(item.getKey(), item.getValue()));
            else entries.add(new Entry(item.getKey(), item.getValue(), typeFromToken(item.getKey())));
            known.add(item.getKey());
            added++;
        }
        if (entries.size() > MAX_ENTRIES) throw tooMany();
        return added;
    }

    static String typeFromToken(String token) {
        Matcher matcher = Pattern.compile("^\\[\\[(.*?)\\d+_[0-9a-f]{12}]]$").matcher(token);
        String label = matcher.matches() ? matcher.group(1) : "";
        for (SensitiveType type : SensitiveType.values()) if (type.getLabel().equals(label)) return type.getCode();
        return label.contains("XX") ? SensitiveType.ADDRESS.getCode() : "CUSTOM";
    }

    private static String term(String value) {
        String clean = value == null ? "" : value.trim();
        if (clean.isEmpty() || clean.length() > 200 || SensitiveTextEngine.TOKEN.matcher(clean).find()) throw new IllegalArgumentException(LangText.of(
                "原文词条不能为空、不能含编号，且最长200字符", "Originals must be non-empty, contain no placeholder, and be at most 200 characters"));
        return clean;
    }

    private static String type(String code) {
        return code != null && (code.equals("CUSTOM") || SensitiveType.fromCode(code) != null) ? code : "CUSTOM";
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException(LangText.of("映射表内容无效，请刷新后重试", "The mapping list is invalid; reload it and try again"));
    }

    private static IllegalArgumentException tooMany() {
        return new IllegalArgumentException(LangText.of("映射表超过20000项", "The mapping list exceeds 20,000 entries"));
    }

    public String encrypt(String password) throws Exception {
        String sealed = SensitiveRecoveryKit.seal(PREFIX, JSON.writeValueAsBytes(this), password);
        if (sealed.length() > 8_000_000) throw new IllegalArgumentException(LangText.of("映射表超过8MB", "The mapping list exceeds 8 MB"));
        return sealed;
    }

    public static SensitiveMapping decrypt(String content, String password) {
        try {
            SensitiveMapping mapping = JSON.readValue(SensitiveRecoveryKit.open(PREFIX, content, password), SensitiveMapping.class);
            if (mapping.scope == null || !mapping.scope.matches("[0-9a-f]{12}") || mapping.next < 1
                    || mapping.entries == null || mapping.entries.size() > MAX_ENTRIES) throw new IllegalArgumentException();
            for (Entry entry : mapping.entries) {
                if (entry == null || entry.value == null || entry.token == null || entry.variants == null || entry.legacy == null
                        || !SensitiveTextEngine.TOKEN.matcher(entry.token).matches()) throw new IllegalArgumentException();
                List<Variant> all = new ArrayList<>(entry.variants);
                all.addAll(entry.legacy);
                for (Variant variant : all) {
                    if (variant == null || variant.value == null || variant.token == null
                            || !SensitiveTextEngine.TOKEN.matcher(variant.token).matches()) throw new IllegalArgumentException();
                }
                entry.type = type(entry.type);
            }
            return mapping;
        } catch (Exception e) {
            // Never reflect parsing errors or decrypted material into responses/logs.
            throw new IllegalArgumentException(LangText.of("本项目脱敏映射表密码不正确或文件已损坏",
                    "Incorrect password for this project's mapping list, or the mapping file is damaged"));
        }
    }
}
