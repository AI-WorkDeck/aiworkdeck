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
final class CommentBatch {

    /** 上限是模型侧约束：参数太长会撞单次输出长度上限，整轮工具调用被丢弃。 */
    static final int MAX = 20;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String EXAMPLE = "[{\"anchorText\":\"原文\",\"comment\":\"批注\"}]";

    private CommentBatch() {
    }

    /**
     * @param place 写入一条，返回执行端回执（JSON 或 {@code Error:} 串）
     */
    static String run(String commentsJson, Function<Map<String, Object>, String> place) {
        List<Map<String, Object>> items;
        try {
            items = JSON.readValue(commentsJson == null ? "" : commentsJson, new TypeReference<>() {});
        } catch (Exception e) {
            return "Error: " + LangText.of("commentsJson 不是合法的 JSON 数组，示例：", "commentsJson is not a valid JSON array. Example: ") + EXAMPLE;
        }
        if (items == null || items.isEmpty()) {
            return "Error: " + LangText.of("commentsJson 至少要有一条批注，示例：", "commentsJson needs at least one comment. Example: ") + EXAMPLE;
        }
        if (items.size() > MAX) {
            return "Error: " + LangText.of("一批最多 " + MAX + " 条，本次给了 " + items.size() + " 条，一条都没有写入，请拆成多批",
                    "At most " + MAX + " comments per call; " + items.size() + " were given and none was written. Split them into several calls");
        }

        int added = 0;
        ArrayNode failed = JSON.createArrayNode();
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
            String error = error(receipt(raw));
            if (error == null) {
                added++;
                continue;
            }
            if (EditorBridgeService.isEditorBootingOutput(raw)) {
                // 编辑器还在启动，这一条没有执行：编排器靠回执里的码让模型等一等再试，原样交回
                if (added == 0 && failed.isEmpty()) return raw;
                stopped = error;
                break;
            }
            if (error.startsWith(OfficeBridgeService.TIMEOUT_PREFIX)) {
                // 执行端没有回应：剩下的逐条再等只会白等；这一条可能已经写入，不能放进「请重发」的 failed
                stopped = LangText.of("文档窗口没有回应", "The document window did not answer");
                unknown = ++next;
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
     * 模型引长句时会用省略号缩写（「4.2 ……逾期未签署的，视为已签收」），整串在文档里找不到。
     * 取其中最长的一段连续原文再找；没有省略号返回 null。是否唯一仍由调用方核对。
     */
    static String longestPiece(String anchorText) {
        String longest = "";
        String[] pieces = anchorText.split("…+|\\.{3,}");
        for (String piece : pieces) if (piece.strip().length() > longest.length()) longest = piece.strip();
        return pieces.length > 1 && longest.length() >= 6 ? longest : null;
    }

    /** 原文必须全文唯一，不猜位置。{@code count} 是文档里的处数。 */
    static String notUnique(int count) {
        return "Error: " + LangText.of("这段原文在文档中有 " + count + " 处，请换成全文唯一的原文（更长一些，或相邻的一句）",
                "This text occurs " + count + " times. Use a text that occurs only once (a longer piece, or the sentence next to it)");
    }

    private static void fail(ArrayNode failed, int at, Map<String, Object> item, String error) {
        String anchor = text(item, "anchorText");
        failed.addObject().put("index", at + 1)
                .put("anchorText", anchor.length() > 40 ? anchor.substring(0, 40) + "…" : anchor)
                .put("error", error);
    }
}
