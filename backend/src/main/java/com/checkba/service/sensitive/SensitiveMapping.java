// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sensitive;

import com.checkba.model.SensitiveType;
import com.checkba.service.LangText;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.regex.Matcher;

/**
 * Per-project placeholder mapping shared by every redaction round (dev-board#1897).
 *
 * <p>One project keeps one fixed token scope and a running counter, so the same entity gets the
 * same placeholder in every round and new entities are appended. Merging two entries keeps the
 * absorbed entry's token as a {@code mergedTokens} alias: every placeholder ever handed out stays
 * restorable, and {@link #replaceEntries} refuses edits that would drop one. The mapping only
 * travels encrypted ({@link #encrypt}); it is never part of a model request.
 */
public final class SensitiveMapping {
    public static final String PREFIX = "AWD-MAPPING-1:";
    static final int MAX_ENTRIES = 20000;
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final class Entry {
        public String token;
        public String value;
        public String type;
        public List<String> aliases = new ArrayList<>();
        public List<String> mergedTokens = new ArrayList<>();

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

    /** Placeholder for an original (canonical value or alias), if this project already assigned one. */
    public Optional<String> tokenFor(String value) {
        for (Entry entry : entries) {
            if (entry.value.equals(value) || entry.aliases.contains(value)) return Optional.of(entry.token);
        }
        return Optional.empty();
    }

    /** Canonical original restored for a primary or merged token. */
    public String originalOf(String token) {
        for (Entry entry : entries) if (entry.token.equals(token) || entry.mergedTokens.contains(token)) return entry.value;
        return null;
    }

    /** Every original this project redacts, with its type code (canonical values and aliases). */
    public Map<String, String> knownValues() {
        Map<String, String> values = new LinkedHashMap<>();
        for (Entry entry : entries) {
            values.putIfAbsent(entry.value, entry.type);
            for (String alias : entry.aliases) values.putIfAbsent(alias, entry.type);
        }
        return values;
    }

    /** token → original for every primary and merged token. */
    public Map<String, String> restoreMap() {
        Map<String, String> map = new LinkedHashMap<>();
        for (Entry entry : entries) {
            map.put(entry.token, entry.value);
            for (String merged : entry.mergedTokens) map.put(merged, entry.value);
        }
        return map;
    }

    public Set<String> allTokens() { return restoreMap().keySet(); }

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

    /**
     * Folds a per-file recovery kit (pre-#1897 rounds) into the project mapping so its tokens restore
     * and its originals keep their old placeholder in later rounds. Returns how many tokens were new.
     */
    public int importKit(Map<String, String> kit) {
        Set<String> known = new HashSet<>(allTokens());
        int added = 0;
        for (var item : kit.entrySet()) {
            if (known.contains(item.getKey())) continue;
            Entry owner = entries.stream().filter(e -> e.value.equals(item.getValue()) || e.aliases.contains(item.getValue()))
                    .findFirst().orElse(null);
            if (owner != null) owner.mergedTokens.add(item.getKey());
            else entries.add(new Entry(item.getKey(), item.getValue(), typeFromToken(item.getKey())));
            known.add(item.getKey());
            added++;
        }
        if (entries.size() > MAX_ENTRIES) throw tooMany();
        return added;
    }

    static String typeFromToken(String token) {
        Matcher matcher = java.util.regex.Pattern.compile("^\\[\\[(.*?)\\d+_[0-9a-f]{12}]]$").matcher(token);
        String label = matcher.matches() ? matcher.group(1) : "";
        for (SensitiveType type : SensitiveType.values()) if (type.getLabel().equals(label)) return type.getCode();
        return label.contains("XX") ? SensitiveType.ADDRESS.getCode() : "CUSTOM";
    }

    /**
     * User edit from the mapping list: edit originals, merge duplicates (absorbed tokens move to
     * {@code mergedTokens}), add terms manually (blank token → assigned here). Tokens are immutable:
     * a proposal may not invent tokens, and every existing token must survive somewhere.
     */
    public void replaceEntries(List<Entry> proposed) {
        if (proposed == null || proposed.size() > MAX_ENTRIES) throw tooMany();
        Set<String> previous = allTokens();
        Set<String> seenTokens = new HashSet<>(), seenValues = new HashSet<>();
        List<Entry> clean = new ArrayList<>();
        List<Entry> fresh = new ArrayList<>();
        for (Entry raw : proposed) {
            if (raw == null) throw invalid();
            Entry entry = new Entry(raw.token == null ? "" : raw.token.trim(), term(raw.value), type(raw.type));
            if (raw.aliases != null) for (String alias : raw.aliases) {
                String value = term(alias);
                if (!value.equals(entry.value) && !entry.aliases.contains(value)) entry.aliases.add(value);
            }
            if (raw.mergedTokens != null) entry.mergedTokens.addAll(raw.mergedTokens.stream().filter(Objects::nonNull).map(String::trim).distinct().toList());
            for (String value : withAliases(entry)) {
                if (!seenValues.add(value)) throw new IllegalArgumentException(LangText.of(
                        "同一原文只能对应一个编号，请合并重复项：" , "Each original may map to only one placeholder; merge the duplicates: ") + value);
            }
            List<String> tokens = new ArrayList<>(entry.mergedTokens);
            if (!entry.token.isEmpty()) tokens.add(entry.token);
            else if (!entry.mergedTokens.isEmpty()) throw invalid();
            for (String token : tokens) {
                if (!previous.contains(token) || !seenTokens.add(token)) throw invalid();
            }
            if (entry.token.isEmpty()) fresh.add(entry);
            clean.add(entry);
        }
        if (!seenTokens.containsAll(previous)) throw new IllegalArgumentException(LangText.of(
                "不能删除已用过的编号，否则含该编号的版本将无法还原；如需归并请使用“合并”",
                "Placeholders already used cannot be deleted, or versions containing them could not be restored; use Merge instead"));
        entries = clean;
        for (Entry entry : fresh) {
            entries.remove(entry);
            String token = add(entry.value, entry.type, SensitiveTextEngine.label(entry.type, entry.value), Set.of());
            entries.get(entries.size() - 1).aliases.addAll(entry.aliases);
            entry.token = token;
        }
    }

    private static List<String> withAliases(Entry entry) {
        List<String> values = new ArrayList<>(entry.aliases);
        values.add(0, entry.value);
        return values;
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
                if (entry == null || entry.value == null || entry.token == null || entry.aliases == null || entry.mergedTokens == null
                        || !SensitiveTextEngine.TOKEN.matcher(entry.token).matches()
                        || entry.mergedTokens.stream().anyMatch(t -> t == null || !SensitiveTextEngine.TOKEN.matcher(t).matches())) {
                    throw new IllegalArgumentException();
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
