// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.checkba.service.LangText;
import com.checkba.service.plugin.PluginBridgeException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 表的一列（一个要问每份文件的问题）。插件传来，宿主校验上限（第三方插件同样适用）。
 *
 * <p>promptHash：SHA-256( UTF-8( JSON.stringify([title, prompt, type, choices || [], guidance || '']) ) ) 的前 32 个十六进制字符，
 * 按插件<b>传来的原值</b>算（不去首尾空白、不补默认类型；没给的 title/prompt/type 是 null），转义同 JavaScript 的 JSON.stringify。
 * 插件可以用同一配方对自己发出的列算，与格子上的 promptHash 比较判断「问题改过、答案过期」。
 */
public record ExtractionColumn(String id, String title, String prompt, String type, List<String> choices,
                               String guidance, String promptHash) {

    public static final int MAX_COLUMNS = 30;
    public static final int MAX_TITLE = 200;
    public static final int MAX_PROMPT = 500;
    public static final int MAX_GUIDANCE = 1000;
    public static final int MAX_CHOICES = 30;
    public static final int MAX_CHOICE = 100;
    public static final Set<String> TYPES = Set.of("text", "yesno", "date", "amount", "quote", "choice");
    static final Pattern ID = Pattern.compile("[A-Za-z0-9:._-]{1,64}");
    private static final ObjectMapper JSON = new ObjectMapper();

    public static List<ExtractionColumn> parseAll(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw PluginBridgeException.invalid(LangText.of("columns 不能为空", "columns is required"));
        }
        if (list.size() > MAX_COLUMNS) {
            throw PluginBridgeException.quota(LangText.of("一次最多 " + MAX_COLUMNS + " 列", "At most " + MAX_COLUMNS + " columns per run"));
        }
        List<ExtractionColumn> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Object o : list) {
            ExtractionColumn c = parse(o);
            if (!ids.add(c.id())) throw PluginBridgeException.invalid(LangText.of("列 id 重复：", "Duplicate column id: ") + c.id());
            out.add(c);
        }
        return out;
    }

    static ExtractionColumn parse(Object raw) {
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
        return new ExtractionColumn(id, title, prompt, type, List.copyOf(choices), guidance,
                hash(m.get("title"), m.get("prompt"), m.get("type"), ch, m.get("guidance")));
    }

    /** 运行落库的列规格里带着发起时算的 promptHash（规格本身是归一后的值，重算会不一样）。 */
    ExtractionColumn withPromptHash(String hash) {
        return new ExtractionColumn(id, title, prompt, type, choices, guidance, hash);
    }

    /** 对插件传来的原值算，与插件端 JSON.stringify([title, prompt, type, choices || [], guidance || '']) 逐字节一致。 */
    static String hash(Object title, Object prompt, Object type, Object choices, Object guidance) {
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
        return Map.of("id", id, "title", title, "prompt", prompt, "type", type, "choices", choices, "guidance", guidance,
                "promptHash", promptHash);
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
