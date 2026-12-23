// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

/**
 * 模型自己写出来的「工具结果」不许进聊天流、也不许回喂模型（dev-board#1975 / #1981 / #1982）。
 *
 * <p>病灶：长对话里模型（实测默认 Qwen 路由）照着历史里的工具轨迹，把一次调用整段写成文字：
 * {@code <process><tool_code>x(...)</tool_code><tool_output status="SUCCESS">编的结果</tool_output></process>
 * <final>按编的结果作答</final>}。XML 兜底随后才真去执行，但「已插入图片」「只有 1 项未完成」这类
 * 编出来的成功与表格已经流给了用户，还留在上下文里污染下一轮。
 *
 * <p>规则（与流式切分无关，整串与逐 token 结果一致）：
 * <ul>
 *   <li>{@code <tool_output …>…</tool_output>} 一律丢弃——真实结果只由编排器发，从不经模型正文；</li>
 *   <li>出现过 {@code <tool_code>} 之后的 {@code <final>…</final>} 丢弃——协议要求写完调用就停，
 *       此时的「最终回答」必然写在结果出来之前。</li>
 * </ul>
 * 未闭合的被丢弃块一直丢到结尾。用 indexOf 扫描，不用正则剥标签。
 */
final class ModelAuthoredResultFilter {

    private static final String TOOL_OUTPUT = "tool_output";
    private static final String FINAL = "final";
    private static final String TOOL_CODE_OPEN = "<tool_code";

    private final StringBuilder pending = new StringBuilder();
    private String suppressing;
    private boolean sawToolCall;
    private boolean dropped;
    private int fed;
    /** 丢弃的各段在喂进来的全文里的起止。 */
    private final java.util.List<int[]> droppedRanges = new java.util.ArrayList<>();

    java.util.List<int[]> droppedRanges() {
        return droppedRanges;
    }

    /** 整段剥离（历史 / 回喂用）。 */
    static String strip(String text) {
        if (text == null || (!text.contains("<" + TOOL_OUTPUT) && !text.contains("<" + FINAL))) return text;
        ModelAuthoredResultFilter f = new ModelAuthoredResultFilter();
        return f.feed(text) + f.flush();
    }

    /** 本轮是否丢弃过内容。 */
    boolean droppedAny() {
        return dropped;
    }

    /** 喂一段流式文本，返回此刻可以放行的部分（可能为空：疑似标签开头先压着）。 */
    String feed(String token) {
        if (token == null || token.isEmpty()) return "";
        pending.append(token);
        fed += token.length();
        StringBuilder out = new StringBuilder();
        while (pending.length() > 0) {
            if (suppressing != null) {
                String close = "</" + suppressing + ">";
                int at = pending.indexOf(close);
                if (at >= 0) {
                    pending.delete(0, at + close.length());
                    suppressing = null;
                    droppedRanges.get(droppedRanges.size() - 1)[1] = fed - pending.length();
                    continue;
                }
                // 收尾标签可能被切开：留下最后 close.length()-1 个字符，其余丢掉
                int keep = Math.min(pending.length(), close.length() - 1);
                pending.delete(0, pending.length() - keep);
                return out.toString();
            }
            int lt = pending.indexOf("<");
            if (lt < 0) {
                out.append(pending);
                pending.setLength(0);
                break;
            }
            out.append(pending, 0, lt);
            pending.delete(0, lt);
            String opened = openedSuppressedTag();
            if (opened == null) {
                // 还可能长成要拦的标签：等更多字符
                return out.toString();
            }
            if (!opened.isEmpty()) {
                suppressing = opened;
                dropped = true;
                droppedRanges.add(new int[] {fed - pending.length(), 0});
                continue;
            }
            if (startsWith(TOOL_CODE_OPEN) && pending.length() > TOOL_CODE_OPEN.length()) {
                sawToolCall = true;
            }
            out.append('<');
            pending.deleteCharAt(0);
        }
        return out.toString();
    }

    /** 流结束：压着的残片放行；未闭合的被丢弃块整段丢掉。 */
    String flush() {
        String rest = suppressing == null ? pending.toString() : "";
        if (suppressing != null) droppedRanges.get(droppedRanges.size() - 1)[1] = fed;
        pending.setLength(0);
        suppressing = null;
        return rest;
    }

    /**
     * pending 以 '<' 开头时判定：返回要丢弃的标签名；"" 表示不是要拦的标签（放行这个 '<'）；
     * null 表示字符还不够、可能是。
     */
    private String openedSuppressedTag() {
        String s = verdict(TOOL_OUTPUT);
        if (s == null || !s.isEmpty()) return s;
        if (sawToolCall) {
            s = verdict(FINAL);
            if (s == null || !s.isEmpty()) return s;
        }
        // <tool_code 本身被切开时也要等，否则 sawToolCall 会漏记
        String head = "<" + "tool_code";
        if (pending.length() <= head.length() && head.startsWith(pending.toString())) return null;
        return "";
    }

    private String verdict(String tag) {
        String open = "<" + tag;
        int n = pending.length();
        if (n <= open.length()) {
            return open.startsWith(pending.toString()) ? null : "";
        }
        if (!startsWith(open)) return "";
        char next = pending.charAt(open.length());
        return next == '>' || next == ' ' || next == '\n' || next == '\t' || next == '/' ? tag : "";
    }

    private boolean startsWith(String prefix) {
        return pending.length() >= prefix.length() && pending.substring(0, prefix.length()).equals(prefix);
    }
}
