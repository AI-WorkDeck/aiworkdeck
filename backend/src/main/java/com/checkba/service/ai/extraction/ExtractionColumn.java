// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.checkba.service.LangText;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.util.AppLocale;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 表的一列（一个要问每份文件的问题）。插件传来，宿主校验上限（第三方插件同样适用）。
 *
 * <p>promptHash：
 * <ul>
 *   <li>未声明 {@code dependsOn} 且未挂 {@code playbookFileId} 时：保持既有公式
 *       {@code SHA-256(JSON.stringify([title, prompt, type, choices || [], guidance || '']))} 的前 32 个十六进制字符，
 *       与历史单元格及第三方插件逐字节兼容。</li>
 *   <li>声明了 {@code dependsOn} 或挂了 {@code playbookFileId} 时：追加 {@code [dependsOn, playbookFileId || null]}
 *       参与哈希，改依赖或换参考标准时能准确标出「待重跑」。</li>
 * </ul>
 */
public record ExtractionColumn(String id, String title, String prompt, String type, List<String> choices,
                               String guidance, String promptHash, List<String> dependsOn, Long playbookFileId,
                               String outputLanguage, String dateFormat, String amountFormat) {

    public static final int MAX_COLUMNS = 50;
    public static final int MAX_TITLE = 200;
    public static final int MAX_PROMPT = 500;
    public static final int MAX_GUIDANCE = 1000;
    public static final int MAX_CHOICES = 30;
    public static final int MAX_CHOICE = 100;
    public static final int MAX_DEPENDS_ON = 5;
    public static final int MAX_OUTPUT_LANGUAGE = 32;
    public static final int MAX_TABLE_INSTRUCTIONS = 4000;
    public static final Set<String> TYPES = Set.of("text", "yesno", "date", "amount", "quote", "choice", "manual");
    public static final Set<String> DATE_FORMATS = Set.of("iso", "zh");
    public static final Set<String> AMOUNT_FORMATS = Set.of("original", "wan", "currency");
    static final Pattern ID = Pattern.compile("[A-Za-z0-9:._-]{1,64}");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 兼容既有 7 参构造（无依赖、无参考标准）。 */
    public ExtractionColumn(String id, String title, String prompt, String type, List<String> choices,
                            String guidance, String promptHash) {
        this(id, title, prompt, type, choices, guidance, promptHash, List.of(), null, null, null, null);
    }

    /** 兼容 9 参构造（有依赖/参考标准，无每列语言/格式）。 */
    public ExtractionColumn(String id, String title, String prompt, String type, List<String> choices,
                            String guidance, String promptHash, List<String> dependsOn, Long playbookFileId) {
        this(id, title, prompt, type, choices, guidance, promptHash, dependsOn, playbookFileId, null, null, null);
    }

    public boolean isManual() {
        return "manual".equals(type);
    }

    public static String normalizeTableInstructions(Object raw) {
        if (raw == null) return "";
        if (!(raw instanceof String s)) {
            throw PluginBridgeException.invalid(LangText.of("tableInstructions 必须是字符串", "tableInstructions must be a string"));
        }
        String clean = s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ").trim();
        if (clean.length() > MAX_TABLE_INSTRUCTIONS) {
            throw PluginBridgeException.quota(LangText.of("全表审阅指令超过 " + MAX_TABLE_INSTRUCTIONS + " 字",
                    "Table instructions exceed " + MAX_TABLE_INSTRUCTIONS + " characters"));
        }
        return clean;
    }

    /** 仅用于 promptHash 计算的语言归一：与插件 table-model.js normOutputLang 保持逐字节一致。 */
    static String hashOutputLanguage(Object raw) {
        if (raw == null) return "";
        if (!(raw instanceof String s)) {
            throw PluginBridgeException.invalid(LangText.of("outputLanguage 必须是字符串", "outputLanguage must be a string"));
        }
        String clean = s.replaceAll("[\\p{Cntrl}]+", " ").trim();
        if (clean.isEmpty() || "auto".equalsIgnoreCase(clean)) return "";
        if ("zh".equalsIgnoreCase(clean)) return "zh-CN";
        if ("en".equalsIgnoreCase(clean)) return "en-US";
        return clean.length() > MAX_OUTPUT_LANGUAGE ? clean.substring(0, MAX_OUTPUT_LANGUAGE) : clean;
    }

    private static final Map<String, String> LANGUAGE_NAME_ALIASES = Map.ofEntries(
            Map.entry("chinese", "zh-CN"), Map.entry("simplified chinese", "zh-CN"), Map.entry("中文", "zh-CN"),
            Map.entry("简体中文", "zh-CN"), Map.entry("中文（简体）", "zh-CN"), Map.entry("汉语", "zh-CN"),
            Map.entry("traditional chinese", "zh-TW"), Map.entry("繁體中文", "zh-TW"), Map.entry("繁体中文", "zh-TW"),
            Map.entry("english", "en-US"), Map.entry("英文", "en-US"), Map.entry("英语", "en-US"), Map.entry("英語", "en-US"),
            Map.entry("japanese", "ja-JP"), Map.entry("日文", "ja-JP"), Map.entry("日语", "ja-JP"), Map.entry("日語", "ja-JP"),
            Map.entry("korean", "ko-KR"), Map.entry("韩文", "ko-KR"), Map.entry("韩语", "ko-KR"), Map.entry("韓語", "ko-KR"),
            Map.entry("french", "fr-FR"), Map.entry("法文", "fr-FR"), Map.entry("法语", "fr-FR"), Map.entry("法語", "fr-FR"),
            Map.entry("german", "de-DE"), Map.entry("德文", "de-DE"), Map.entry("德语", "de-DE"), Map.entry("德語", "de-DE"),
            Map.entry("spanish", "es-ES"), Map.entry("西班牙文", "es-ES"), Map.entry("西班牙语", "es-ES"),
            Map.entry("portuguese", "pt-BR"), Map.entry("葡萄牙文", "pt-BR"), Map.entry("葡萄牙语", "pt-BR"),
            Map.entry("italian", "it-IT"), Map.entry("意大利文", "it-IT"), Map.entry("意大利语", "it-IT"),
            Map.entry("russian", "ru-RU"), Map.entry("俄文", "ru-RU"), Map.entry("俄语", "ru-RU"),
            Map.entry("arabic", "ar-SA"), Map.entry("阿拉伯文", "ar-SA"), Map.entry("阿拉伯语", "ar-SA"),
            Map.entry("thai", "th-TH"), Map.entry("泰文", "th-TH"), Map.entry("泰语", "th-TH"),
            Map.entry("vietnamese", "vi-VN"), Map.entry("越南文", "vi-VN"), Map.entry("越南语", "vi-VN"),
            Map.entry("malay", "ms-MY"), Map.entry("马来语", "ms-MY"),
            Map.entry("indonesian", "id-ID"), Map.entry("印尼语", "id-ID"),
            Map.entry("dutch", "nl-NL"), Map.entry("荷兰语", "nl-NL"),
            Map.entry("greek", "el-GR"), Map.entry("希腊语", "el-GR"),
            Map.entry("turkish", "tr-TR"), Map.entry("土耳其语", "tr-TR"),
            Map.entry("hindi", "hi-IN"), Map.entry("印地语", "hi-IN")
    );

    public static String normalizeOutputLanguage(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof String s)) {
            throw PluginBridgeException.invalid(LangText.of("outputLanguage 必须是字符串", "outputLanguage must be a string"));
        }
        String clean = s.replaceAll("[\\p{Cntrl}]+", " ").trim();
        if (clean.isEmpty() || "auto".equalsIgnoreCase(clean)) return null;
        if (clean.length() > MAX_OUTPUT_LANGUAGE) {
            throw PluginBridgeException.invalid(LangText.of("输出语言长度不能超过 " + MAX_OUTPUT_LANGUAGE + " 字符",
                    "outputLanguage cannot exceed " + MAX_OUTPUT_LANGUAGE + " characters"));
        }
        if ("zh".equalsIgnoreCase(clean)) return "zh-CN";
        if ("en".equalsIgnoreCase(clean)) return "en-US";
        String norm = AppLocale.normalize(clean);
        if (norm != null && AppLocale.isSupported(norm)) return norm;
        String lower = clean.toLowerCase(java.util.Locale.ROOT);
        String mapped = LANGUAGE_NAME_ALIASES.get(lower);
        if (mapped != null) return mapped;
        for (AppLocale loc : AppLocale.values()) {
            if (loc.englishName().equalsIgnoreCase(clean) || loc.nativeName().equalsIgnoreCase(clean)) {
                return loc.code();
            }
        }
        return clean;
    }

    public static List<ExtractionColumn> parseAll(Object raw) {
        return parseAll(raw, null);
    }

    public static List<ExtractionColumn> parseAll(Object raw, String tableInstructions) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw PluginBridgeException.invalid(LangText.of("columns 不能为空", "columns is required"));
        }
        if (list.size() > MAX_COLUMNS) {
            throw PluginBridgeException.quota(LangText.of("一次最多 " + MAX_COLUMNS + " 列", "At most " + MAX_COLUMNS + " columns per run"));
        }
        List<ExtractionColumn> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Object o : list) {
            ExtractionColumn c = parse(o, tableInstructions);
            if (!ids.add(c.id())) throw PluginBridgeException.invalid(LangText.of("列 id 重复：", "Duplicate column id: ") + c.id());
            out.add(c);
        }
        validateAcyclic(out);
        return out;
    }

    static ExtractionColumn parse(Object raw) {
        return parse(raw, null);
    }

    public static ExtractionColumn parse(Object raw, String tableInstructions) {
        if (!(raw instanceof Map<?, ?> m)) throw PluginBridgeException.invalid(LangText.of("列必须是对象", "Each column must be an object"));
        String id = str(m.get("id"));
        if (id == null || !ID.matcher(id).matches()) {
            throw PluginBridgeException.invalid(LangText.of("列 id 只能是 1–64 位字母、数字或 : . _ -", "Column ids must be 1-64 letters, digits or : . _ -"));
        }
        String title = trimmed(m.get("title"));
        String prompt = trimmed(m.get("prompt"));
        if (title.isEmpty() && prompt.isEmpty()) {
            throw PluginBridgeException.invalid(LangText.of("列 " + id + " 缺少标题与问题", "Column " + id + " has no title or prompt"));
        }
        if (title.length() > MAX_TITLE || prompt.length() > MAX_PROMPT) {
            throw PluginBridgeException.quota(LangText.of("列 " + id + " 的标题超过 " + MAX_TITLE + " 字或问题超过 " + MAX_PROMPT + " 字",
                    "Column " + id + ": title over " + MAX_TITLE + " or prompt over " + MAX_PROMPT + " characters"));
        }
        String type = str(m.get("type"));
        if (type == null || type.isEmpty()) type = "text";
        if (!TYPES.contains(type)) throw PluginBridgeException.invalid(LangText.of("列类型不支持：", "Unsupported column type: ") + type);
        List<String> choices = new ArrayList<>();
        Object ch = m.get("choices");
        if (ch != null) {
            if (!(ch instanceof List<?> cl) || cl.size() > MAX_CHOICES) {
                throw PluginBridgeException.invalid(LangText.of("choices 最多 " + MAX_CHOICES + " 项", "choices allows at most " + MAX_CHOICES + " items"));
            }
            for (Object c : cl) {
                String s = trimmed(c);
                if (s.isEmpty() || s.length() > MAX_CHOICE) {
                    throw PluginBridgeException.invalid(LangText.of("选项应为 1–" + MAX_CHOICE + " 字", "Choices must be 1-" + MAX_CHOICE + " characters"));
                }
                choices.add(s);
            }
        }
        if ("choice".equals(type) && choices.isEmpty()) {
            throw PluginBridgeException.invalid(LangText.of("选择题列需要 choices", "A choice column needs choices"));
        }
        String guidance = trimmed(m.get("guidance"));
        if (guidance.length() > MAX_GUIDANCE) {
            throw PluginBridgeException.quota(LangText.of("guidance 超过 " + MAX_GUIDANCE + " 字", "guidance exceeds " + MAX_GUIDANCE + " characters"));
        }
        Object rawDeps = m.get("dependsOnColumnIds") != null ? m.get("dependsOnColumnIds") : m.get("dependsOn");
        List<String> dependsOn = parseDependsOn(id, rawDeps);
        Long playbookFileId = parsePlaybookFileId(m.get("playbookFileId"));
        String outputLanguage = normalizeOutputLanguage(m.get("outputLanguage"));
        String hashLang = hashOutputLanguage(m.get("outputLanguage"));
        String dateFormat = parseFormat(m.get("dateFormat"), DATE_FORMATS, "dateFormat");
        String amountFormat = parseFormat(m.get("amountFormat"), AMOUNT_FORMATS, "amountFormat");
        String normInst = tableInstructions == null ? "" : tableInstructions.trim();
        String computedHash = hash(m.get("title"), m.get("prompt"), m.get("type"), ch, m.get("guidance"),
                dependsOn, playbookFileId, hashLang, normInst);
        return new ExtractionColumn(id, title, prompt, type, List.copyOf(choices), guidance, computedHash,
                dependsOn, playbookFileId, outputLanguage, dateFormat, amountFormat);
    }

    private static String parseFormat(Object raw, Set<String> allowed, String fieldName) {
        if (raw == null || (raw instanceof String s && s.isEmpty())) return null;
        if (!(raw instanceof String s)) {
            throw PluginBridgeException.invalid(LangText.of(fieldName + " 无效", "Invalid " + fieldName));
        }
        String v = s.trim().toLowerCase(java.util.Locale.ROOT);
        if (v.isEmpty()) return null;
        if (!allowed.contains(v)) {
            throw PluginBridgeException.invalid(LangText.of("不支持的 " + fieldName + "：" + v, "Unsupported " + fieldName + ": " + v));
        }
        return v;
    }

    private static List<String> parseDependsOn(String selfId, Object raw) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw PluginBridgeException.invalid(LangText.of("dependsOnColumnIds 必须是列 id 数组", "dependsOnColumnIds must be an array of column ids"));
        }
        if (list.size() > MAX_DEPENDS_ON) {
            throw PluginBridgeException.invalid(LangText.of("单列最多依赖 " + MAX_DEPENDS_ON + " 列", "A column may depend on at most " + MAX_DEPENDS_ON + " columns"));
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Object item : list) {
            String dep = str(item);
            if (dep == null || !ID.matcher(dep).matches()) {
                throw PluginBridgeException.invalid(LangText.of("依赖列 id 无效", "Invalid dependency column id"));
            }
            if (dep.equals(selfId)) {
                throw PluginBridgeException.invalid(LangText.of("列不能依赖自己：", "A column cannot depend on itself: ") + selfId);
            }
            seen.add(dep);
        }
        return List.copyOf(seen);
    }

    private static Long parsePlaybookFileId(Object raw) {
        if (raw == null || "".equals(raw)) return null;
        if (raw instanceof Number n && n.longValue() > 0 && n.doubleValue() == n.longValue()) return n.longValue();
        if (raw instanceof String s && s.trim().matches("\\d{1,18}")) return Long.valueOf(s.trim());
        throw PluginBridgeException.invalid(LangText.of("playbookFileId 无效", "Invalid playbookFileId"));
    }

    /** 校验本次运行内的列依赖无环（依赖不在本次运行列表中的列允许：运行时从表里已有格子取）。 */
    static void validateAcyclic(List<ExtractionColumn> cols) {
        Map<String, ExtractionColumn> byId = new HashMap<>();
        for (ExtractionColumn c : cols) byId.put(c.id(), c);
        Map<String, Integer> state = new HashMap<>(); // 0=unvisited, 1=visiting, 2=done
        for (ExtractionColumn c : cols) {
            if (state.getOrDefault(c.id(), 0) == 0) dfsCycle(c.id(), byId, state);
        }
    }

    private static void dfsCycle(String id, Map<String, ExtractionColumn> byId, Map<String, Integer> state) {
        state.put(id, 1);
        ExtractionColumn c = byId.get(id);
        if (c != null) {
            for (String dep : c.dependsOn()) {
                if (!byId.containsKey(dep)) continue;
                int st = state.getOrDefault(dep, 0);
                if (st == 1) {
                    throw PluginBridgeException.invalid(LangText.of("列依赖存在循环：", "Circular column dependency involving: ") + id);
                }
                if (st == 0) dfsCycle(dep, byId, state);
            }
        }
        state.put(id, 2);
    }

    /**
     * 按依赖关系拆成拓扑波次：第 0 波为无本轮前置依赖的列，第 k 波只依赖第 &lt;k 波的列；
     * 同波次内保持原有顺序。无任何本轮依赖时只返回单一波次，与既有批处理行为完全一致。
     */
    public static List<List<ExtractionColumn>> topologicalLayers(List<ExtractionColumn> cols) {
        if (cols.isEmpty()) return List.of();
        Map<String, ExtractionColumn> byId = new LinkedHashMap<>();
        for (ExtractionColumn c : cols) byId.put(c.id(), c);
        Map<String, Integer> depth = new HashMap<>();
        int maxDepth = 0;
        for (ExtractionColumn c : cols) {
            int d = computeDepth(c.id(), byId, depth, new HashSet<>());
            maxDepth = Math.max(maxDepth, d);
        }
        List<List<ExtractionColumn>> layers = new ArrayList<>();
        for (int i = 0; i <= maxDepth; i++) layers.add(new ArrayList<>());
        for (ExtractionColumn c : cols) layers.get(depth.get(c.id())).add(c);
        return layers;
    }

    private static int computeDepth(String id, Map<String, ExtractionColumn> byId, Map<String, Integer> memo, Set<String> visiting) {
        Integer cached = memo.get(id);
        if (cached != null) return cached;
        if (!visiting.add(id)) {
            throw PluginBridgeException.invalid(LangText.of("列依赖存在循环：", "Circular column dependency involving: ") + id);
        }
        int d = 0;
        ExtractionColumn c = byId.get(id);
        if (c != null) {
            for (String dep : c.dependsOn()) {
                if (byId.containsKey(dep)) {
                    d = Math.max(d, computeDepth(dep, byId, memo, visiting) + 1);
                }
            }
        }
        visiting.remove(id);
        memo.put(id, d);
        return d;
    }

    /** 运行落库的列规格里带着发起时算的 promptHash（规格本身是归一后的值，重算会不一样）。 */
    ExtractionColumn withPromptHash(String hash) {
        return new ExtractionColumn(id, title, prompt, type, choices, guidance, hash, dependsOn, playbookFileId,
                outputLanguage, dateFormat, amountFormat);
    }

    /** 兼容既有 5 参签名。 */
    public static String hash(Object title, Object prompt, Object type, Object choices, Object guidance) {
        return hash(title, prompt, type, choices, guidance, List.of(), null, null, null);
    }

    /** 兼容 7 参签名。 */
    public static String hash(Object title, Object prompt, Object type, Object choices, Object guidance,
                              List<String> dependsOn, Long playbookFileId) {
        return hash(title, prompt, type, choices, guidance, dependsOn, playbookFileId, null, null);
    }

    /** 对插件传来的原值算，与插件端 table-model.js promptHash 逐字节一致。 */
    public static String hash(Object title, Object prompt, Object type, Object choices, Object guidance,
                              List<String> dependsOn, Long playbookFileId,
                              String outputLanguage, String tableInstructions) {
        try {
            StringBuilder json = new StringBuilder("[");
            jsValue(json, title);
            json.append(',');
            jsValue(json, prompt);
            json.append(',');
            jsValue(json, type);
            json.append(",[");
            if (choices instanceof List<?> list) {
                for (int i = 0; i < list.size(); i++) {
                    if (i > 0) json.append(',');
                    jsValue(json, list.get(i));
                }
            }
            json.append("],");
            jsValue(json, guidance == null || "".equals(guidance) ? "" : guidance);
            String normLang = hashOutputLanguage(outputLanguage);
            String normInst = tableInstructions == null ? "" : tableInstructions.trim();
            boolean hasV2 = !normLang.isEmpty() || !normInst.isEmpty();
            boolean hasV1 = (dependsOn != null && !dependsOn.isEmpty()) || playbookFileId != null;
            if (hasV1 || hasV2) {
                json.append(",[");
                if (dependsOn != null) {
                    for (int i = 0; i < dependsOn.size(); i++) {
                        if (i > 0) json.append(',');
                        jsValue(json, dependsOn.get(i));
                    }
                }
                json.append("],");
                jsValue(json, playbookFileId == null ? null : String.valueOf(playbookFileId));
            }
            if (hasV2) {
                json.append(',');
                jsValue(json, normLang);
                json.append(',');
                jsValue(json, normInst);
            }
            json.append(']');
            byte[] d = MessageDigest.getInstance("SHA-256").digest(json.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 存进 extraction_run_column.spec_json 的形状（与插件传入的一致，另带 promptHash）。 */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", title);
        m.put("prompt", prompt);
        m.put("type", type);
        m.put("choices", choices);
        m.put("guidance", guidance);
        m.put("promptHash", promptHash);
        if (!dependsOn.isEmpty()) m.put("dependsOnColumnIds", dependsOn);
        if (playbookFileId != null) m.put("playbookFileId", playbookFileId);
        if (outputLanguage != null) m.put("outputLanguage", outputLanguage);
        if (dateFormat != null) m.put("dateFormat", dateFormat);
        if (amountFormat != null) m.put("amountFormat", amountFormat);
        return m;
    }

    /** JSON.stringify 对一个值的写法：字符串按 JavaScript 的转义（控制字符与落单的代理项写成小写十六进制的转义）。 */
    private static void jsValue(StringBuilder sb, Object v) throws Exception {
        if (v == null) {
            sb.append("null");
            return;
        }
        if (!(v instanceof String s)) {
            sb.append(JSON.writeValueAsString(v));
            return;
        }
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    boolean lone = Character.isHighSurrogate(c) ? !(i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)))
                            : Character.isLowSurrogate(c) && !(i > 0 && Character.isHighSurrogate(s.charAt(i - 1)));
                    if (c < 0x20 || lone) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }

    private static String str(Object o) {
        return o instanceof String s ? s.trim() : null;
    }

    private static String trimmed(Object o) {
        if (o == null) return "";
        if (!(o instanceof String s)) throw PluginBridgeException.invalid(LangText.of("列字段必须是字符串", "Column fields must be strings"));
        return s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ").trim();
    }
}
