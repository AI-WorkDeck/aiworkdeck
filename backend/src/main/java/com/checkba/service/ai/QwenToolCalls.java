// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;

import java.util.List;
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
 *
 * <p>整段与流式走同一个 {@link Scanner}：代码围栏、行内代码、{@code <tool_code>}/{@code <code>} 里的一律原样，
 * 状态跨分片记住，结果与怎么切分无关。
 */
final class QwenToolCalls {

    private static final Pattern HEAD = Pattern.compile("<function=([A-Za-z_]\\w*)>|<([A-Za-z_]\\w*)>(?=\\s*<parameter=)");
    /** 流式时可能是头的前半截：还没写完的标签，或写完的标签后面还没轮到 {@code <parameter=}。 */
    private static final Pattern PARTIAL_HEAD = Pattern.compile("<(?:function=\\w*|[A-Za-z_]\\w*(?:>\\s*(<[a-z=]*)?)?)?");
    private static final Pattern PARAM_HEAD = Pattern.compile("<parameter=([A-Za-z_]\\w*)>");
    private static final Pattern PARTIAL_PARAM_HEAD = Pattern.compile("<parameter=(?:[A-Za-z_]\\w*)?");
    private static final String PARAM_OPEN = "<parameter=";
    private static final String PARAM_CLOSE = "</parameter>";
    private static final String CLOSE = "</function>";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static final int NOT_A_CALL = -1;
    private static final int UNFINISHED = -2;

    private QwenToolCalls() {
    }

    static boolean mayContain(String text) {
        return text != null && text.contains(CLOSE);
    }

    /** 整段改写；没写完的块原样保留，由编排器的「写成文字的调用没执行」守卫处理。 */
    static String rewrite(String text) {
        return rewrite(text, List.of());
    }

    /**
     * 整段改写，同一条消息还带着原生调用：工具名和参数都相同的是回声，拿掉（还原会执行两遍）；
     * 不同的照样改写留在正文里，编排器会告诉模型这一步没做。
     */
    static String rewrite(String text, List<ToolExecutionRequest> nativeCalls) {
        return mayContain(text) ? new Scanner(true, nativeCalls).run(text, true) : text;
    }

    /**
     * 正文里的调用与某条原生调用是同一步：工具名相同、参数逐字段相同。两边都是字符串时逐字比（{@code 甲} 与 {@code "甲"}
     * 是两份内容）；只有一边不是字符串时，才把字符串那边按 JSON 读出来比。拿不准就不算同一步。
     */
    static boolean echoes(String name, String argsJson, List<ToolExecutionRequest> nativeCalls) {
        for (ToolExecutionRequest req : nativeCalls) {
            if (req.name().equals(name) && argsJson != null && sameArgs(readArgs(argsJson), readArgs(req.arguments()))) return true;
        }
        return false;
    }

    private static JsonNode readArgs(String argsJson) {
        return readJson(argsJson == null || argsJson.isBlank() ? "{}" : argsJson);
    }

    private static boolean sameArgs(JsonNode a, JsonNode b) {
        if (!(a instanceof ObjectNode) || !(b instanceof ObjectNode) || a.size() != b.size()) return false;
        for (var fields = a.fields(); fields.hasNext(); ) {
            var field = fields.next();
            JsonNode x = field.getValue();
            JsonNode y = b.get(field.getKey());
            if (y == null) return false;
            if (x.isTextual() != y.isTextual()) {
                if (x.isTextual()) x = readJson(x.textValue());
                else y = readJson(y.textValue());
            }
            if (x == null || !x.equals(y)) return false;
        }
        return true;
    }

    private static JsonNode readJson(String text) {
        try {
            return JSON.readTree(text);
        } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
            return null;
        }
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
                    || PARTIAL_PARAM_HEAD.matcher(rest).matches();
            return partial ? UNFINISHED : NOT_A_CALL;
        }
    }

    private static String toXml(String name, ObjectNode args) {
        // JSON 里 "<\\/" 与 "</" 等价：参数值里的 </tool_code> 不能提前结束这次调用
        return DsmlToolCalls.toXml(new DsmlToolCalls.Call(name, args.toString().replace("</", "<\\/")));
    }

    /** 流式过滤：可能是调用的从头扣住，写完改写后吐出；一旦看出不是就原样放行。 */
    static final class StreamFilter {
        private final Scanner scanner = new Scanner(false, List.of());

        String feed(String chunk) {
            return chunk == null || chunk.isEmpty() ? "" : scanner.run(chunk, false);
        }

        /** 流结束：参数写到一半的调用不给用户看，其余扣着的都放行。 */
        String finish() {
            return scanner.run("", true);
        }
    }

    /** 逐段扫描；没有定论的尾巴留在 {@link #pending}，等下一片。代码的边界与 {@link XmlToolCallParser} 的 CODE_SPAN 一致。 */
    static final class Scanner {
        private final boolean keepUnfinished;
        private final List<ToolExecutionRequest> nativeCalls;
        private final StringBuilder pending = new StringBuilder();
        /** 正在原样放行的一段（围栏、tool_code）的结束标记；null = 不在里面。 */
        private String rawUntil;
        /** 前面有一个反引号，同一行里还没等到另一个：可能是行内代码，也可能只是一个字符。 */
        private boolean tick;

        Scanner(boolean keepUnfinished, List<ToolExecutionRequest> nativeCalls) {
            this.keepUnfinished = keepUnfinished;
            this.nativeCalls = nativeCalls;
        }

        String run(String chunk, boolean last) {
            String s = pending.append(chunk).toString();
            StringBuilder out = new StringBuilder();
            int copied = 0;
            int i = 0;
            while (i < s.length()) {
                if (rawUntil != null) {
                    int close = s.indexOf(rawUntil, i);
                    if (close < 0) {
                        i = last ? s.length() : s.length() - partialTail(s, i, rawUntil);
                        break;
                    }
                    i = close + rawUntil.length();
                    rawUntil = null;
                    continue;
                }
                char c = s.charAt(i);
                if (tick && (c == '`' || c == '\n')) {
                    tick = false;
                    i++;
                    continue;
                }
                if (c == '`' || c == '~') {
                    String fence = c == '`' ? "```" : "~~~";
                    boolean full = s.startsWith(fence, i);
                    if (!full && !last && fence.startsWith(s.substring(i, Math.min(s.length(), i + 3)))) break;
                    if (c == '`' || full) {
                        if (tick && !leaveTick(s, i, last)) {
                            int end = s.indexOf('`', i);
                            if (end < 0) break;
                            i = end;
                            continue;
                        }
                        if (full) rawUntil = fence;
                        else tick = true;
                        i += full ? 3 : 1;
                    } else {
                        i++;
                    }
                    continue;
                }
                if (c != '<') {
                    i++;
                    continue;
                }
                String rawTag = s.startsWith("<tool_code>", i) ? "tool_code" : s.startsWith("<code>", i) ? "code" : null;
                Matcher head = HEAD.matcher(s).region(i, s.length());
                boolean call = rawTag == null && head.lookingAt();
                ObjectNode args = JSON.createObjectNode();
                int end = call ? scan(s, head.end(), args) : NOT_A_CALL;
                boolean undecided = !last && (end == UNFINISHED || (rawTag == null && !call && partialHead(s, i)));
                if (rawTag == null && end == NOT_A_CALL && !undecided) {
                    i++;
                    continue;
                }
                if (tick && !leaveTick(s, i, last)) {
                    int close = s.indexOf('`', i);
                    if (close < 0) break;
                    i = close;
                    continue;
                }
                if (undecided) break;
                if (rawTag != null) {
                    rawUntil = "</" + rawTag + ">";
                    i += rawTag.length() + 2;
                } else if (end == UNFINISHED) {
                    // 参数写到一半的，剩下的全是它的值；还没写到参数的只是普通文字
                    boolean started = s.substring(head.end()).stripLeading().startsWith(PARAM_OPEN);
                    if (keepUnfinished || !started) {
                        i++;
                        continue;
                    }
                    out.append(s, copied, i);
                    copied = i = s.length();
                } else {
                    String name = head.group(1) != null ? head.group(1) : head.group(2);
                    out.append(s, copied, i);
                    if (!echoes(name, args.toString(), nativeCalls)) out.append(toXml(name, args));
                    copied = i = end;
                }
            }
            pending.delete(0, i);
            return out.append(s, copied, i).toString();
        }

        /** 前面那个反引号能不能确定只是一个字符（同一行里不会再有第二个）；能就离开行内代码状态。 */
        private boolean leaveTick(String s, int from, boolean last) {
            int close = s.indexOf('`', from);
            int line = s.indexOf('\n', from);
            boolean plain = line >= 0 && (close < 0 || line < close) || close < 0 && last;
            if (plain) tick = false;
            return plain;
        }

        private static boolean partialHead(String s, int from) {
            Matcher m = PARTIAL_HEAD.matcher(s).region(from, s.length());
            return m.matches() && (m.group(1) == null || PARAM_OPEN.startsWith(m.group(1)));
        }

        private static int partialTail(String s, int from, String marker) {
            int n = Math.min(marker.length() - 1, s.length() - from);
            while (n > 0 && !s.endsWith(marker.substring(0, n))) n--;
            return n;
        }
    }
}
