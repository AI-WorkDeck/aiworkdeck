// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Qwen 工具模板写进正文时的统一处置（dev-board#2867）：{@code <function=名><parameter=键>值</parameter></function>}
 * 或 {@code <名><parameter=键>值</parameter></function>}。
 *
 * <p>{@link XmlToolCallParser} 早就认这两种写法并照常执行，但原文没有从正文里拿掉：流式时直接显示、随后落库
 * （2026-12-26 Windows 走查，{@code <todo_write><parameter=todos>…}，界面把工具代号换成了「更新任务清单」）。
 * 这里改写成本协议的文本调用 {@code <tool_code>名({json})</tool_code>}，执行路径不变，界面显示成一步操作。
 * 头与 {@code </function>} 之间只能是参数块，否则不是调用、原样保留。
 */
final class QwenToolCalls {

    private static final Pattern HEAD = Pattern.compile("<function=([A-Za-z_]\\w*)>|<([A-Za-z_]\\w*)>(?=\\s*<parameter=)");
    /** 流式时可能是头的前半截：还没写完的标签，或写完的标签后面还没轮到 {@code <parameter=}。 */
    private static final Pattern PARTIAL_HEAD = Pattern.compile("<(?:[A-Za-z_]\\w*(?:=\\w*|>\\s*)?)?");
    private static final Pattern PARAM_HEAD = Pattern.compile("<parameter=([A-Za-z_]\\w*)>");
    private static final Pattern CODE_SPAN = Pattern.compile("(?s)```.*?(?:```|$)|~~~.*?(?:~~~|$)|`[^`\\n]*`");
    private static final String PARAM_OPEN = "<parameter=";
    private static final String PARAM_CLOSE = "</parameter>";
    private static final String CLOSE = "</function>";
    private static final String TOOL_CODE = "<tool_code>";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final int NOT_A_CALL = -1;
    private static final int UNFINISHED = -2;

    private QwenToolCalls() {
    }

    static boolean mayContain(String text) {
        return text != null && text.contains(CLOSE);
    }

    /** 整段改写；没写完的块原样保留，由编排器的「写成文字的调用没执行」守卫处理。代码围栏与行内代码里的不动。 */
    static String rewrite(String text) {
        return rewrite(text, false);
    }

    /** 整段拿掉：同一条消息已有原生调用时，正文里的是回声，还原会执行两遍。 */
    static String strip(String text) {
        return rewrite(text, true);
    }

    private static String rewrite(String text, boolean drop) {
        if (!mayContain(text)) return text;
        Matcher head = HEAD.matcher(blankCodeSpans(text));
        StringBuilder out = new StringBuilder();
        int pos = 0;
        int from = 0;
        while (from < text.length() && head.find(from)) {
            ObjectNode args = JSON.createObjectNode();
            int end = scan(text, head.end(), args);
            if (end < 0 || (head.group(1) == null && args.isEmpty()) || insideToolCode(text.substring(0, head.start()))) {
                from = head.end();
                continue;
            }
            out.append(text, pos, head.start());
            if (!drop) out.append(toXml(head, args));
            pos = end;
            from = end;
        }
        return out.append(text.substring(pos)).toString();
    }

    /** 从头之后逐个读参数块，读到 {@code </function>} 返回它的结尾；否则返回「不是调用」或「还没写完」。 */
    private static int scan(String text, int at, ObjectNode args) {
        while (true) {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++;
            if (text.startsWith(CLOSE, at)) return at + CLOSE.length();
            Matcher p = PARAM_HEAD.matcher(text).region(at, text.length());
            if (p.lookingAt()) {
                int close = text.indexOf(PARAM_CLOSE, p.end());
                if (close < 0) return UNFINISHED;
                String value = text.substring(p.end(), close);
                if (value.startsWith("\n")) value = value.substring(1);
                if (value.endsWith("\n")) value = value.substring(0, value.length() - 1);
                args.put(p.group(1), value);
                at = close + PARAM_CLOSE.length();
                continue;
            }
            String rest = text.substring(at);
            boolean partial = CLOSE.startsWith(rest) || PARAM_OPEN.startsWith(rest)
                    || (rest.startsWith(PARAM_OPEN) && rest.indexOf('>') < 0);
            return partial ? UNFINISHED : NOT_A_CALL;
        }
    }

    private static String toXml(Matcher head, ObjectNode args) {
        // JSON 里 "<\/" 与 "</" 等价：参数值里的 </tool_code> 不能提前结束这次调用
        String json = args.toString().replace("</", "<\\/");
        return DsmlToolCalls.toXml(new DsmlToolCalls.Call(head.group(1) != null ? head.group(1) : head.group(2), json));
    }

    /** 模型已经自己包了 {@code <tool_code>}：本来就不显示，再包一层反而解析不了。 */
    private static boolean insideToolCode(String before) {
        return before.stripTrailing().endsWith(TOOL_CODE);
    }

    private static String blankCodeSpans(String text) {
        Matcher m = CODE_SPAN.matcher(text);
        StringBuilder sb = new StringBuilder(text);
        while (m.find()) {
            for (int i = m.start(); i < m.end(); i++) sb.setCharAt(i, ' ');
        }
        return sb.toString();
    }

    /** 流式过滤：从头开始整块扣住，写完按 {@link #rewrite} 吐出；一旦看出不是调用就原样放行。 */
    static final class StreamFilter {
        private final StringBuilder pending = new StringBuilder();
        /** 已放行正文的末尾，只用来看紧挨着的是不是 {@code <tool_code>}。 */
        private String sent = "";

        String feed(String chunk) {
            if (chunk == null || chunk.isEmpty()) return "";
            pending.append(chunk);
            String buf = pending.toString();
            StringBuilder out = new StringBuilder();
            Matcher head = HEAD.matcher(buf);
            int pos = 0;
            int from = 0;
            int keep = -1;
            while (from < buf.length() && head.find(from)) {
                if (insideToolCode(sent + buf.substring(0, head.start()))) {
                    from = head.end();
                    continue;
                }
                ObjectNode args = JSON.createObjectNode();
                int end = scan(buf, head.end(), args);
                if (end == UNFINISHED) {
                    keep = head.start();
                    break;
                }
                if (end < 0) {
                    from = head.end();
                    continue;
                }
                out.append(buf, pos, head.start()).append(toXml(head, args));
                pos = end;
                from = end;
            }
            if (keep < 0) keep = partialHead(buf, from);
            out.append(buf, pos, keep);
            pending.delete(0, keep);
            String visible = out.toString();
            String tail = sent + visible;
            sent = tail.substring(Math.max(0, tail.length() - 32));
            return visible;
        }

        /** 流结束：没写完的调用不给用户看，其余放行。 */
        String finish() {
            String buf = pending.toString();
            pending.setLength(0);
            return HEAD.matcher(buf).lookingAt() ? "" : buf;
        }

        private static int partialHead(String buf, int from) {
            int last = buf.lastIndexOf('<');
            if (last < from) return buf.length();
            // "<todo_write>\n<param"：头在倒数第二个 '<'
            int before = last > 0 ? buf.lastIndexOf('<', last - 1) : -1;
            if (before >= from && PARAM_OPEN.startsWith(buf.substring(last)) && buf.substring(before, last).contains(">")
                    && PARTIAL_HEAD.matcher(buf.substring(before, last)).matches()) return before;
            return PARTIAL_HEAD.matcher(buf.substring(last)).matches() ? last : buf.length();
        }
    }
}
