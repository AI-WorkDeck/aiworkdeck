// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.LangText;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.OfficeBridgeService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 一次工具调用写入多条批注（dev-board#2826）：office_add_comments 与 doc_add_comments 共用。
 *
 * <p>模型一次给出整批，省掉每条批注一次的模型往返；落笔仍是逐条下发现有的单条命令 {@code add_comment}。
 * 所以旧版插件照常可用，律师看得到批注一条条出现，按停止时已写的都是完整批注，一条失败不影响其余。
 */
public final class CommentBatch {

    /** 上限是模型侧约束：参数太长会撞单次输出长度上限，整轮工具调用被丢弃。 */
    static final int MAX = 20;
    /** 真收到时放行到这么多：参数已经完整到达，整批拒绝只会让模型把同样的内容再写一遍；审查收齐核对后也是一次写完。 */
    private static final int ACCEPTED = 100;

    private static final java.util.regex.Pattern PLAIN_ITEM = java.util.regex.Pattern.compile(
            "\\{\\s*\"anchorText\"\\s*:\\s*\"(.*?)\"\\s*,\\s*\"comment\"\\s*:\\s*\"(.*?)\"\\s*}(?=\\s*(?:,\\s*\\{|]\\s*$))", java.util.regex.Pattern.DOTALL);

    /**
     * 模型在批注里直接写英文双引号、忘了转义时，JSON 解析不了，重写整批要再付一遍输出。
     * 只在整串严格是「anchorText + comment」条目的排列时按字段边界取出，有一点对不上就返回 null。
     */
    private static List<Map<String, Object>> unescapedQuotes(String raw) {
        if (raw == null) return null;
        java.util.regex.Matcher m = PLAIN_ITEM.matcher(raw);
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        int end = 0;
        while (m.find()) {
            if (!raw.substring(end, m.start()).strip().equals(items.isEmpty() ? "[" : ",")) return null;
            if (m.group(1).contains("\"anchorText\"") || m.group(2).contains("\"anchorText\"")) return null;
            items.add(new java.util.LinkedHashMap<>(Map.of("anchorText", plain(m.group(1)), "comment", plain(m.group(2)))));
            end = m.end();
        }
        return !items.isEmpty() && raw.substring(end).strip().equals("]") ? items : null;
    }

    private static String plain(String s) {
        return s.replace("\\n", "\n").replace("\\\"", "\"");
    }

    /** 没用整串、改用其中一段时，把实际用的原文记在条目里，回执据此说明挂在哪。 */
    static final String USED = "usedText";
    /** 写入命令已经发出。没有它时，超时出在找位置，这一条肯定没有写入。 */
    static final String SENT = "sent";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String EXAMPLE = "[{\"anchorText\":\"原文\",\"comment\":\"批注\"}]";

    private CommentBatch() {
    }

    /** 清单里的条目；格式不对返回 null。 */
    public static List<Map<String, Object>> items(String commentsJson) {
        try {
            return JSON.readValue(commentsJson == null ? "" : commentsJson, new TypeReference<>() {});
        } catch (Exception e) {
            return unescapedQuotes(commentsJson);
        }
    }

    /** 模型没调工具、把清单直接写成了文字时，从里面读出来；整段话就是一个清单才算，读不出返回 null。 */
    public static List<Map<String, Object>> itemsInText(String text) {
        String s = text == null ? "" : text.replaceAll("```(?:json)?|</?final>", "").strip();
        return s.startsWith("[") && s.endsWith("]") ? items(s) : null;
    }

    /**
     * @param place 写入一条，返回执行端回执（JSON 或 {@code Error:} 串）
     */
    static String run(String commentsJson, Function<Map<String, Object>, String> place) {
        List<Map<String, Object>> items = items(commentsJson);
        // 合同审查第二遍里这一段没有新问题时传 []（ReviewSecondPass）
        if (items != null && items.isEmpty()) {
            return com.checkba.service.ai.ToolRegistry.ToolResult.UNCHANGED_PREFIX + LangText.of("清单是空的，没有写入批注", "the list is empty, no comment was written");
        }
        if (items == null) {
            return "Error: " + LangText.of("commentsJson 不是合法的 JSON 数组，示例：", "commentsJson is not a valid JSON array. Example: ") + EXAMPLE;
        }
        if (items.size() > ACCEPTED) {
            return "Error: " + LangText.of("一批最多 " + MAX + " 条，本次给了 " + items.size() + " 条，一条都没有写入，请拆成多批",
                    "At most " + MAX + " comments per call; " + items.size() + " were given and none was written. Split them into several calls");
        }

        int added = 0;
        ArrayNode failed = JSON.createArrayNode();
        ArrayNode placed = JSON.createArrayNode();
        Integer unknown = null;
        String stopped = null;
        int next = 0;
        for (; next < items.size(); next++) {
            ToolContext ctx = ToolContextHolder.get();
            if (ctx != null && ctx.isCancelled()) {
                stopped = LangText.of("用户已停止", "Stopped by the user");
                break;
            }
            Map<String, Object> item = items.get(next);
            if (item == null || text(item, "comment").isBlank()) {
                fail(failed, next, item, LangText.of("批注内容不能为空", "The comment is empty"));
                continue;
            }
            String raw = place.apply(item);
            JsonNode receipt = receipt(raw);
            String error = error(receipt);
            if (error == null) {
                added++;
                if (item.containsKey(USED)) placed.add(LangText.of("第 " + (next + 1) + " 条挂在「", "Item " + (next + 1) + " is on \"")
                        + text(item, USED) + LangText.of("」", "\""));
                continue;
            }
            if (EditorBridgeService.isEditorBootingOutput(raw)) {
                // 编辑器还在启动，这一条没有执行：编排器靠回执里的码让模型等一等再试，原样交回
                if (added == 0 && failed.isEmpty()) return raw;
                stopped = error;
                break;
            }
            if (error.startsWith(OfficeBridgeService.TIMEOUT_PREFIX) || receipt.path("outcomeUnknown").asBoolean()) {
                // 执行端没有回应：剩下的逐条再等只会白等；这一条可能已经写入，不能放进「请重发」的 failed
                stopped = ctx != null && ctx.isCancelled() ? LangText.of("用户已停止", "Stopped by the user")
                        : LangText.of("文档窗口没有回应", "The document window did not answer");
                if (item.containsKey(SENT)) unknown = ++next;
                break;
            }
            fail(failed, next, item, error);
        }

        ObjectNode out = JSON.createObjectNode();
        // 一条都没写成时整体按失败回报（ToolResult 认以 error 开头的 JSON）
        if (added == 0) {
            out.put("error", stopped != null ? stopped : LangText.of("没有写入任何批注", "No comment was written"));
        }
        out.put("added", added).put("requested", items.size());
        out.set("failed", failed);
        if (!placed.isEmpty()) out.set("placed", placed);
        if (added == items.size()) out.put("note", LangText.of("全部写入，不要再提交一遍", "All written; do not submit them again"));
        if (stopped != null) out.put("stopped", stopped);
        if (unknown != null) {
            out.put("unknown", unknown).put("outcomeUnknown", true);
            out.put("note", LangText.of("第 " + unknown + " 条可能已经写入：先读批注核对，不要直接重发",
                    "Item " + unknown + " may already be written: read the comments first, do not simply resend it"));
        }
        if (stopped != null && next < items.size()) out.put("notWritten", (next + 1) + "-" + items.size());
        return out.toString();
    }

    static String text(Map<String, Object> item, String key) {
        Object v = item == null ? null : item.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    static JsonNode receipt(String raw) {
        try {
            JsonNode node = JSON.readTree(raw == null ? "" : raw);
            if (node != null && node.isObject()) return node;
        } catch (Exception e) {
            // 不是 JSON：按失败原文回报
        }
        return JSON.createObjectNode().put("error", raw == null || raw.isBlank()
                ? LangText.of("执行端没有返回结果", "No result was returned") : raw);
    }

    /** null = 写入成功。Office 桥失败带 error；桌面编辑器失败是 success=false + message。 */
    static String error(JsonNode receipt) {
        if (receipt.hasNonNull("error")) return receipt.get("error").asText();
        if (receipt.has("success") && !receipt.get("success").asBoolean()) return receipt.path("message").asText("failed");
        return null;
    }

    /**
     * 找到可以挂批注的那段原文：先按整串找；整串找不到时（模型用省略号缩写长句，或引了相邻的几行）
     * 从长到短试其中连续的几段。每一段都是照抄的原文，仍须全文唯一。
     *
     * @param count 这段原文在文档里的处数；找不成时返回执行端的错误回执
     * @return 可用的原文，或错误串（{@link Place#error}）
     */
    static Place place(String anchorText, Function<String, Object> count) {
        List<String> tries = new java.util.ArrayList<>(List.of(anchorText));
        java.util.Arrays.stream(anchorText.split("…+|\\.{3,}|[\\r\\n]+")).map(String::strip)
                .filter(piece -> piece.length() >= 6 && !piece.equals(anchorText))
                .sorted(java.util.Comparator.comparingInt(String::length).reversed()).forEach(tries::add);
        int most = 0;
        for (String text : tries) {
            Object found = count.apply(text);
            if (!(found instanceof Integer n)) return new Place(null, String.valueOf(found), false);
            if (n == 1) return new Place(text, null, false);
            most = Math.max(most, n);
        }
        return new Place(null, most > 1 ? notUnique(most) : notFound(), most == 0);
    }

    /** missing = 一处都没找到（区别于不唯一、执行端报错）。 */
    record Place(String text, String error, boolean missing) {
    }

    /**
     * 逐字找不到时，按引号、全半角、空白、大小写的写法差异在正文里再找一次，返回文档里的原文。
     * 不交给执行端去宽松匹配：WPS 端有多处时会直接取第一处。
     */
    static Place placeLoosely(String anchorText, String body) {
        List<Integer> at = new java.util.ArrayList<>();
        String haystack = fold(body, at);
        String needle = fold(anchorText, new java.util.ArrayList<>());
        int first = needle.isEmpty() ? -1 : haystack.indexOf(needle);
        if (first < 0) return new Place(null, notFound(), true);
        int count = 0;
        for (int i = first; i >= 0; i = haystack.indexOf(needle, i + 1)) count++;
        if (count > 1) return new Place(null, notUnique(count), false);
        String text = body.substring(at.get(first), at.get(first + needle.length() - 1) + 1);
        // 跨了段落：Word 查找不跨段，插件会退到其中一行的第一处，可能落到另一方名下
        if (text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0) {
            return new Place(null, "Error: " + LangText.of("这段原文跨了两段，请只引其中一段", "This text runs over two paragraphs; quote only one of them"), false);
        }
        return new Place(text, null, false);
    }

    /** Word 查找一次最多这么长；更长的不用去找，直接取其中一段。 */
    static final int SEARCH_LIMIT = 255;

    static Place tooLong() {
        return new Place(null, "Error: " + LangText.of("这段原文超过 " + SEARCH_LIMIT + " 字，请截取其中全文唯一的一段", "This text is longer than " + SEARCH_LIMIT + " characters; use a piece of it that occurs only once"), true);
    }

    /**
     * 整串挂不上（太长，或者模型在原文前后多写了几个字）时，取它与正文连续相同的最长一段。
     * 要占引文的六成、或者本身就够长，并且全文只有这一处，否则按找不到处理，不猜位置。
     */
    static Place placeByPart(String anchorText, String body) {
        String needle = fold(anchorText, new java.util.ArrayList<>());
        String best = "", raw = "";
        StringBuilder all = new StringBuilder();
        for (String line : body.split("[\\r\\n\\t\\x07]+")) {
            List<Integer> at = new java.util.ArrayList<>();
            String hay = fold(line, at);
            all.append(hay).append('\n');
            int[] run = new int[needle.length() + 1];
            for (int i = 0; i < hay.length(); i++) {
                for (int j = needle.length(); j > 0; j--) {
                    run[j] = hay.charAt(i) == needle.charAt(j - 1) ? run[j - 1] + 1 : 0;
                    if (run[j] <= best.length()) continue;
                    best = needle.substring(j - run[j], j);
                    raw = line.substring(at.get(i - run[j] + 1), at.get(i) + 1);
                }
            }
        }
        // 汉字一个字顶外文三个字母
        int unit = best.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) ? 1 : 3;
        if (best.length() < 8 * unit || best.length() * 10 < needle.length() * 6 && best.length() < 40 * unit) return new Place(null, notFound(), true);
        if (raw.length() > SEARCH_LIMIT) {
            raw = raw.substring(0, SEARCH_LIMIT);
            // 外文不切在词中间
            if (unit > 1 && raw.lastIndexOf(' ') > 0) raw = raw.substring(0, raw.lastIndexOf(' '));
            raw = raw.strip();
            best = fold(raw, new java.util.ArrayList<>());
        }
        int count = 0;
        for (int i = all.indexOf(best); i >= 0; i = all.indexOf(best, i + 1)) count++;
        return count == 1 ? new Place(raw, null, false) : new Place(null, notUnique(count), false);
    }

    /** @param at 折叠后每个字符在原文里的下标 */
    private static String fold(String s, List<Integer> at) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            String c = java.text.Normalizer.normalize(s.substring(i, i + 1), java.text.Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
            for (char k : c.toCharArray()) {
                if (Character.isWhitespace(k) || Character.isSpaceChar(k) || Character.isISOControl(k) || Character.getType(k) == Character.FORMAT) continue;
                out.append("“”„«»「」『』".indexOf(k) >= 0 ? '"' : "‘’".indexOf(k) >= 0 ? '\'' : "‐‑–—−".indexOf(k) >= 0 ? '-' : k);
                at.add(i);
            }
        }
        return out.toString();
    }

    private static String notFound() {
        return "Error: " + LangText.of("文档里没有找到这段原文，请照抄正文或换一段更短的原文",
                "This text is not in the document. Copy it exactly, or use a shorter piece of it");
    }

    /** 原文必须全文唯一，不猜位置。{@code count} 是文档里的处数。 */
    static String notUnique(int count) {
        return "Error: " + LangText.of("这段原文在文档中有 " + count + " 处，请连同相邻的一行一起给出（会挂在其中全文唯一的一行上），或换一段更长的原文",
                "This text occurs " + count + " times. Give it together with the line next to it (the comment goes on the line that occurs only once), or use a longer piece");
    }

    private static void fail(ArrayNode failed, int at, Map<String, Object> item, String error) {
        String anchor = text(item, "anchorText");
        failed.addObject().put("index", at + 1)
                .put("anchorText", anchor.length() > 40 ? anchor.substring(0, 40) + "…" : anchor)
                .put("error", error);
    }
}
