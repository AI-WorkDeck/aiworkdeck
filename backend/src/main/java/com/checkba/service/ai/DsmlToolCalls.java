// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DeepSeek 原生工具调用语法（DSML）写进正文时的统一处置（dev-board#2224）。
 *
 * <p>实录（2026-12-10，deepseek-v4-pro / OpenRouter）：本轮没给工具（编排器的收尾轮），模型照样在正文里写
 * {@code <｜DSML｜tool_calls><｜DSML｜invoke name="doc_get_document_text"><｜DSML｜parameter name="maxParagraphs"
 * string="false">60</｜DSML｜parameter>…</｜DSML｜invoke></｜DSML｜tool_calls>}。这段原文直接成了用户看到的最后一条回复，
 * 落库时又被剥成 {@code 60 0} 两行残渣，调用本身也没执行。
 *
 * <p>处置：本次请求下发过的工具 → 还原成原生工具调用（与模型走 tool_calls 完全等价）；没下发的 →
 * 改写成本协议的文本调用 {@code <tool_code>名({json})</tool_code>}，交给编排器的 XML 兜底（执行、诚实性守卫、计数照旧）；
 * 解析不出调用的整块丢弃。无论哪种，协议原文都不出现在用户看到的正文里。
 * 全角竖线（U+FF5C）与半角竖线两种写法都认；代码围栏与行内代码里的原样保留。
 */
public final class DsmlToolCalls {

    private static final String BAR = "[\\uFF5C|]";
    private static final Pattern OPENER = Pattern.compile("<" + BAR + "DSML" + BAR + "(tool_calls|invoke)\\b[^>]*>");
    private static final Pattern BLOCK_CLOSE = Pattern.compile("</" + BAR + "DSML" + BAR + "tool_calls>");
    private static final Pattern INVOKE_CLOSE = Pattern.compile("</" + BAR + "DSML" + BAR + "invoke>");
    private static final Pattern INVOKE = Pattern.compile(
            "(?s)<" + BAR + "DSML" + BAR + "invoke\\s+name=\"([^\"]+)\"[^>]*>(.*?)</" + BAR + "DSML" + BAR + "invoke>");
    private static final Pattern PARAM = Pattern.compile(
            "(?s)<" + BAR + "DSML" + BAR + "parameter\\s+name=\"([^\"]+)\"(?:\\s+string=\"(true|false)\")?[^>]*>(.*?)</"
                    + BAR + "DSML" + BAR + "parameter>");
    private static final Pattern CODE_SPAN = Pattern.compile("(?s)```.*?(?:```|$)|~~~.*?(?:~~~|$)|`[^`\\n]*`");
    private static final Pattern CUT_INVOKE = Pattern.compile("<" + BAR + "DSML" + BAR + "invoke(?:\\s+name=\"([^\"]+)\")?");
    private static final String CUT_ARGS = "(\u2026)";
    /** 流式时可能是开头标签前半截的尾巴（两种竖线）。 */
    private static final String[] OPENER_PREFIXES = {"<｜DSML｜", "<|DSML|"};
    private static final ObjectMapper JSON = new ObjectMapper();

    private DsmlToolCalls() {
    }

    /** 一条从 DSML 解析出来的调用；argsJson 是 JSON 对象。 */
    public record Call(String name, String argsJson) {
    }

    /** 改写结果：用户可见的正文 + 应还原成原生调用的那些。 */
    public record Rewritten(String text, List<Call> nativeCalls) {
        public boolean changed(String original) {
            return !nativeCalls.isEmpty() || !text.equals(original);
        }
    }

    public static boolean mayContain(String text) {
        return text != null && text.contains("DSML");
    }

    /** 解析一块 DSML（tool_calls 包着若干 invoke，或单个 invoke）。参数 string="false" 的值按 JSON 读，读不了按字符串。 */
    static List<Call> parseBlock(String block) {
        List<Call> calls = new ArrayList<>();
        Matcher inv = INVOKE.matcher(block);
        while (inv.find()) {
            ObjectNode args = JSON.createObjectNode();
            Matcher p = PARAM.matcher(inv.group(2));
            while (p.find()) {
                String key = p.group(1);
                String raw = p.group(3);
                if ("false".equals(p.group(2))) {
                    try {
                        JsonNode v = JSON.readTree(raw.trim());
                        if (v != null && !v.isMissingNode()) {
                            args.set(key, v);
                            continue;
                        }
                    } catch (Exception ignored) {
                        // 不是合法 JSON：按字符串传，类型交给工具注册表照常转换
                    }
                }
                args.put(key, raw);
            }
            calls.add(new Call(inv.group(1).trim(), args.toString()));
        }
        return calls;
    }

    /** 本协议的文本调用写法（XmlToolCallParser 认 JSON 对象参数）。 */
    static String toXml(Call call) {
        return "<tool_code>" + call.name() + "(" + call.argsJson() + ")</tool_code>";
    }

    /**
     * 整段改写：每块 DSML 按 {@code nativeNames}（本次请求下发的工具名）分流。没有 DSML 时原样返回。
     * 未闭合的块（流被截断）只认其中完整的 invoke，其余丢弃。
     */
    public static Rewritten rewrite(String text, Set<String> nativeNames) {
        List<Call> natives = new ArrayList<>();
        return new Rewritten(rewrite(text, block -> convert(block, nativeNames, natives)), natives);
    }

    /**
     * 整段改写，同一条消息还带着原生调用：工具名和参数都相同的是回声，拿掉（还原会执行两遍）；不同的改写成文本调用
     * 留在正文里，没写完的留一个 {@link #cutOffCode} 标记，都由编排器告诉模型这一步没做。绝不还原成原生调用。
     */
    static String besideNative(String text, List<ToolExecutionRequest> nativeCalls) {
        return rewrite(text, block -> {
            StringBuilder xml = new StringBuilder();
            for (Call call : parseBlock(block)) {
                if (!QwenToolCalls.echoes(call.name(), call.argsJson(), nativeCalls)) xml.append(toXml(call));
            }
            String rest = INVOKE.matcher(block).replaceAll("");
            Matcher cut = CUT_INVOKE.matcher(rest);
            boolean found = cut.find();
            // 一个 invoke 都没写出来就断了的，也算没写完，只是没有名字
            if (found || rest.equals(block) && !BLOCK_CLOSE.matcher(rest).find()) xml.append("<tool_code>").append(cutOffCode(found ? cut.group(1) : null)).append("</tool_code>");
            return xml.toString();
        });
    }

    /** 没写完的调用怎么写：只有名字（可能没有），参数不猜。编排器按 {@link #isCutOff} 认。 */
    static String cutOffCode(String name) {
        return (name == null ? "" : name) + CUT_ARGS;
    }

    static boolean isCutOff(String rawCode) {
        return rawCode.endsWith(CUT_ARGS);
    }

    private static String rewrite(String text, UnaryOperator<String> convert) {
        if (!mayContain(text)) return text == null ? "" : text;
        String visible = blankCodeSpans(text);
        StringBuilder out = new StringBuilder();
        int pos = 0;
        Matcher open = OPENER.matcher(visible);
        while (pos < text.length() && open.find(pos)) {
            int end = blockEnd(visible, open);
            out.append(text, pos, open.start()).append(convert.apply(text.substring(open.start(), end)));
            pos = end;
        }
        return out.append(text.substring(pos)).toString();
    }

    /** 块尾：tool_calls 开头找它的收尾，invoke 开头找 invoke 收尾；找不到就到文末。 */
    private static int blockEnd(String visible, Matcher open) {
        Pattern close = "tool_calls".equals(open.group(1)) ? BLOCK_CLOSE : INVOKE_CLOSE;
        Matcher c = close.matcher(visible);
        return c.find(open.end()) ? c.end() : visible.length();
    }

    private static String convert(String block, Set<String> nativeNames, List<Call> natives) {
        StringBuilder xml = new StringBuilder();
        for (Call call : parseBlock(block)) {
            if (nativeNames != null && nativeNames.contains(call.name())) natives.add(call);
            else xml.append(toXml(call));
        }
        return xml.toString();
    }

    private static String blankCodeSpans(String text) {
        Matcher m = CODE_SPAN.matcher(text);
        if (!m.find()) return text;
        StringBuilder sb = new StringBuilder(text);
        do {
            for (int i = m.start(); i < m.end(); i++) sb.setCharAt(i, ' ');
        } while (m.find());
        return sb.toString();
    }

    /**
     * 流式过滤：DSML 块整块攒住，闭合后按 {@link #rewrite} 同一规则吐出（原生的那部分不吐，收尾时由调用方从全文还原）；
     * 其余正文照常往下走，只扣下可能是开头标签前半截的那一小截尾巴。
     * 流式不看代码围栏（逐 token 判围栏代价大、律所场景里在围栏里写 DSML 的概率可以忽略）；全文改写看围栏。
     */
    public static final class StreamFilter {
        private final Set<String> nativeNames;
        private final StringBuilder pending = new StringBuilder();
        private boolean swallowed;

        public StreamFilter(Set<String> nativeNames) {
            this.nativeNames = nativeNames;
        }

        /** 喂一个分片，返回现在可以给用户看的部分（可能是空串）。 */
        public String feed(String chunk) {
            if (chunk == null || chunk.isEmpty()) return "";
            pending.append(chunk);
            StringBuilder out = new StringBuilder();
            while (true) {
                String buf = pending.toString();
                Matcher open = OPENER.matcher(buf);
                if (open.find()) {
                    out.append(buf, 0, open.start());
                    Pattern close = "tool_calls".equals(open.group(1)) ? BLOCK_CLOSE : INVOKE_CLOSE;
                    Matcher c = close.matcher(buf);
                    if (!c.find(open.end())) {
                        // 块还没写完：从开头标签起整块扣着
                        pending.delete(0, open.start());
                        swallowed = true;
                        return out.toString();
                    }
                    out.append(convert(buf.substring(open.start(), c.end()), nativeNames, new ArrayList<>()));
                    pending.delete(0, c.end());
                    swallowed = true;
                    continue;
                }
                int hold = partialOpenerTail(buf);
                out.append(buf, 0, buf.length() - hold);
                pending.delete(0, buf.length() - hold);
                return out.toString();
            }
        }

        /** 流结束：扣着的尾巴如果不是 DSML 就放出来；没写完的块按完整 invoke 改写，其余丢弃。 */
        public String finish() {
            String buf = pending.toString();
            pending.setLength(0);
            if (buf.isEmpty()) return "";
            if (!OPENER.matcher(buf).find()) return buf;
            return convert(buf, nativeNames, new ArrayList<>());
        }

        /** 本流是否扣下过 DSML（调用方据此给看门狗报活动：攒着的也是模型的真字节）。 */
        public boolean swallowedAny() {
            return swallowed;
        }

        public boolean holding() {
            return pending.length() > 0;
        }

        private static int partialOpenerTail(String buf) {
            int lt = buf.lastIndexOf('<');
            if (lt < 0) return 0;
            String tail = buf.substring(lt);
            for (String p : OPENER_PREFIXES) {
                if (p.startsWith(tail) || (tail.startsWith(p) && tail.indexOf('>') < 0)) return tail.length();
            }
            return 0;
        }
    }
}
