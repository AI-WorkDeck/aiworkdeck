// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * XML 工具调用协议（Root Bubble Protocol 的 &lt;tool_code&gt; 兜底路径）解析器。
 *
 * 部分模型不支持原生 function calling，或在 system prompt 强制 XML 输出时以
 * <pre>&lt;tool_code&gt;tool_name(key="value", ...)&lt;/tool_code&gt;</pre>
 * 形式发起调用。本类负责把这种自由文本解析为规范的 (toolName, argsJson)，
 * 供 {@link ToolRegistry} 统一分发。
 *
 * 容错范围（历史行为保持）：
 * - Python 风格 key="v" / key='v' / 三引号多行字符串 / 转义字符
 * - JSON 风格 tool({"key":"value"})
 * - Gemini 偶发的 &lt;ctrl46&gt; 定界符
 * - 无引号数字参数 key=123
 * - run_python 的多行代码参数优先解析（避免代码内出现其他工具名造成误匹配）
 * - 最长工具名优先匹配（pptx_generate_outline 不被 pptx_generate 抢占）
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class XmlToolCallParser {

    private static final Pattern TOOL_CODE_PATTERN = Pattern.compile("(?s)<(tool_code|code)>(.*?)</\\1>");
    private static final Pattern PROCESS_NAME_PATTERN = Pattern.compile("<process[^>]*name=\"([^\"]*)\"[^>]*>");
    private static final Pattern TAG_HEAD = Pattern.compile("<(/?)([A-Za-z_]\\w*)\\b[^>]*>");
    private static final Pattern ASK_ATTRIBUTE = Pattern.compile("([a-z_]+)\\s*=\\s*(['\"])");
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final ToolRegistry toolRegistry;

    /**
     * 一次解析出的工具调用。
     *
     * @param toolName 解析出的工具名（可能未注册，由分发层判定）
     * @param argsJson 规范化后的 JSON 参数
     * @param rawCode  原始 tool_code 文本（用于日志与反馈消息）
     */
    public record ParsedCall(String toolName, String argsJson, String rawCode, String parseError) {
        public ParsedCall(String toolName, String argsJson, String rawCode) {
            this(toolName, argsJson, rawCode, null);
        }
    }

    /** DeepSeek 原生工具调用语法（全角竖线 DSML 标签）泄漏进正文时的收尾标签。 */
    private static final Pattern LEAKED_DSML_TAG = Pattern.compile("</?[\\uFF5C|]DSML[\\uFF5C|][^>]*>");

    /**
     * 把泄漏的 DeepSeek DSML 收尾标签规整成本协议的 {@code </tool_code>}。
     *
     * <p>病灶（s07「新建一份Word文档」DeepSeek 0/5）：模型按 XML 兜底协议写出
     * {@code <tool_code>write_docx(...)}，却用它原生格式的收尾
     * {@code </｜DSML｜parameter></｜DSML｜invoke></｜DSML｜tool_calls>} 结尾，没有 {@code </tool_code>}。
     * 解析器提不出调用、截断守卫又判定「标签未闭合」，两轮「请重发」后整轮以一句截断说明收尾，
     * 文档始终没建——而内容其实一个字都没缺。这里把<b>第一个</b> DSML 收尾标签当作缺失的
     * {@code </tool_code>}，其余 DSML 标签一律丢弃。
     */
    public static String normalizeLeakedClosers(String content) {
        if (content == null || !content.contains("DSML")) return content;
        // 带开头标签的整块 DSML 调用先改写成本协议的文本调用（dev-board#2224）；以前这里只剥标签，
        // 参数值（如「60」「0」）留成正文残渣、调用本身也丢了。剩下的只会是没有开头的收尾标签（s07 形态）。
        content = DsmlToolCalls.rewrite(content, java.util.Set.of()).text();
        Matcher m = LEAKED_DSML_TAG.matcher(content);
        if (!m.find()) return content;
        int open = content.lastIndexOf("<tool_code>", m.start());
        boolean unclosed = open >= 0 && content.indexOf("</tool_code>", open) < 0;
        String head = content.substring(0, m.start());
        String tail = content.substring(m.start());
        return head + (unclosed ? "</tool_code>" : "") + LEAKED_DSML_TAG.matcher(tail).replaceAll("");
    }

    private static final Pattern CODE_SPAN = Pattern.compile("(?s)```.*?(?:```|$)|~~~.*?(?:~~~|$)|`[^`\\n]*`");
    private static final Pattern CALL_ATTEMPT = Pattern.compile(
            "<(?:tool_code|tool_calls?\\b|function_calls?\\b|function=|invoke\\b|parameter[=\\s]|ask_user[\\s>/]"
            + "|[\\uFF5C|]DSML[\\uFF5C|]|\\|tool_call)");
    private static final Pattern THINKING_OR_TITLE =
            Pattern.compile("(?s)<thinking>.*?(?:</thinking>|$)|<title>.*?</title>");

    /**
     * 正文里有没有「写成文字的工具调用」痕迹（gap R3）：畸形的 {@code <tool_code=…}、严格边界外的
     * {@code <ask_user><parameter=…>}、泄漏的原生调用语法等。只在本轮<b>没有任何工具被执行</b>时用来判
     * 「这一轮不能当正常完成」；代码围栏与行内代码里的不算（那是在讲解，不是在调用）。
     */
    public static boolean containsUnexecutedCallAttempt(String content) {
        return content != null && CALL_ATTEMPT.matcher(CODE_SPAN.matcher(content).replaceAll("")).find();
    }

    /** 完整的 {@code <tool_code>}（组 1）与代码示例，谁在前算谁的：调用参数里的围栏不是示例，示例里的调用不是调用。 */
    private static final Pattern CALL_OR_EXAMPLE = Pattern.compile(
            "(?s)(<tool_code>.*?</tool_code>)|" + CODE_SPAN.pattern() + "|<code>.*?</code>");
    private static final Pattern EMPTY_WRAPPER = Pattern.compile("<(tool_calls?|function_calls?)>\\s*(?:</\\1>|$)");
    private static final Pattern ATTEMPT_NAME = Pattern.compile("<function=([A-Za-z_]\\w*)|<tool_code>\\s*([A-Za-z_]\\w*)"
            + "|<([A-Za-z_]\\w*)>\\s*<parameter=|\"name\"\\s*:\\s*\"([A-Za-z_]\\w*)\"");

    /** 去掉代码示例后的正文；完整的 {@code <tool_code>} 照留。 */
    static String withoutCodeExamples(String content) {
        return CALL_OR_EXAMPLE.matcher(content).replaceAll(m -> m.group(1) == null ? "" : Matcher.quoteReplacement(m.group(1)));
    }

    /**
     * 除了已经解析出来的这些调用，正文里还有没有写坏或没写完的调用（代码示例不算）；有就返回它的工具名，看不出名字返回空串。
     */
    static Optional<String> brokenCall(String content, List<ParsedCall> parsed) {
        String rest = CALL_OR_EXAMPLE.matcher(content).replaceAll("");
        for (ParsedCall call : parsed) rest = rest.replace(call.rawCode(), "");
        rest = EMPTY_WRAPPER.matcher(rest).replaceAll("");
        if (!CALL_ATTEMPT.matcher(rest).find()) return Optional.empty();
        Matcher name = ATTEMPT_NAME.matcher(rest);
        if (!name.find()) return Optional.of("");
        for (int g = 1; g <= name.groupCount(); g++) if (name.group(g) != null) return Optional.of(name.group(g));
        return Optional.of("");
    }

    /** 整轮只有 {@code <thinking>}（可带 {@code <title>}），没有任何给用户看的正文（gap R4）。 */
    public static boolean isThinkingOnly(String content) {
        return content != null && content.contains("<thinking>")
                && THINKING_OR_TITLE.matcher(content).replaceAll("").isBlank();
    }

    /**
     * 某个调用之后的文字（跳过它的 {@code </tool_code>} 与紧随的 {@code </process>}）；找不到调用返回 ""。
     * 用于 XML 兜底里与调用写在同一条回复的正文（dev-board#1971）。
     */
    public static String textAfterCall(String content, String rawCode) {
        if (content == null || rawCode == null || rawCode.isEmpty()) return "";
        int at = content.indexOf(rawCode);
        if (at < 0) return "";
        int close = content.indexOf("</tool_code>", at);
        if (close < 0) return "";
        int from = close + "</tool_code>".length();
        int p = from;
        while (p < content.length() && Character.isWhitespace(content.charAt(p))) p++;
        if (content.startsWith("</process>", p)) from = p + "</process>".length();
        return content.substring(from);
    }

    /**
     * 内容中是否包含 XML 工具调用标签。
     */
    public boolean containsToolCall(String content) {
        return content != null && (content.contains("<tool_code>") || content.contains("<code>")
                || !bareAskUserCalls(content).isEmpty() || !qwenTemplateCalls(content).isEmpty()
                || !bareToolTagCalls(content).isEmpty());
    }

    /**
     * 提取 LLM 自选的 process 展示名（保持历史记录与实时流式一致）。
     */
    public Optional<String> extractProcessName(String content) {
        Matcher m = PROCESS_NAME_PATTERN.matcher(content);
        if (m.find() && m.group(1) != null && !m.group(1).isEmpty()) {
            return Optional.of(m.group(1));
        }
        return Optional.empty();
    }

    /**
     * 解析内容中的全部工具调用（按出现顺序）。
     */
    public List<ParsedCall> parse(String content) {
        List<LocatedCall> calls = new ArrayList<>();
        if (content == null) {
            return List.of();
        }
        Matcher matcher = TOOL_CODE_PATTERN.matcher(content);
        while (matcher.find()) {
            String code = matcher.group(2).trim();
            if (code.isEmpty()) {
                continue;
            }
            for (String statement : splitStatements(code)) {
                if (!statement.isBlank()) {
                    calls.add(new LocatedCall(matcher.start(), parseSingle(statement)));
                }
            }
        }
        calls.addAll(bareAskUserCalls(content));
        calls.addAll(qwenTemplateCalls(content));
        calls.addAll(bareToolTagCalls(content));
        calls.sort(java.util.Comparator.comparingInt(LocatedCall::offset));
        return calls.stream().map(LocatedCall::call).toList();
    }

    private record LocatedCall(int offset, ParsedCall call) {}

    /**
     * Qwen 原生工具模板泄漏进正文：{@code <function=名><parameter=键>值</parameter>…</function>}，
     * 或把工具名直接当标签 {@code <名><parameter=键>值</parameter>…</function>}（2026-11-11 百炼 qwen3.7-flash 实录：
     * 新建文档 / 新建文件夹 / 记住偏好时偶发，纠正一轮后仍照写，整轮什么都没做）。按调用执行，和 vLLM 的 qwen 工具解析同一思路。
     * 代码围栏与行内代码里的不算；参数值一律按字符串传，类型由工具注册表照常转换。
     */
    private static final Pattern QWEN_TEMPLATE_HEAD = Pattern.compile(
            "<function=([A-Za-z_]\\w*)>|<([A-Za-z_]\\w*)>(?=\\s*<parameter=)");
    private static final Pattern QWEN_TEMPLATE_PARAM = Pattern.compile(
            "(?s)<parameter=([A-Za-z_]\\w*)>\\n?(.*?)\\n?</parameter>");

    /** 线性扫描（不用嵌套重复的大正则，免 ReDoS）：找头 → 找最近的 {@code </function>} → 中间只能是参数块。 */
    private List<LocatedCall> qwenTemplateCalls(String content) {
        if (!content.contains("</function>")) return List.of();
        String visible = blankCodeSpans(content);
        List<LocatedCall> calls = new ArrayList<>();
        Matcher head = QWEN_TEMPLATE_HEAD.matcher(visible);
        int from = 0;
        while (from < visible.length() && head.find(from)) {
            int close = visible.indexOf("</function>", head.end());
            if (close < 0) break;
            String body = content.substring(head.end(), close);
            String name = head.group(1) != null ? head.group(1) : head.group(2);
            com.fasterxml.jackson.databind.node.ObjectNode args = JSON.createObjectNode();
            Matcher p = QWEN_TEMPLATE_PARAM.matcher(body);
            StringBuilder rest = new StringBuilder();
            int last = 0;
            while (p.find()) {
                rest.append(body, last, p.start());
                args.put(p.group(1), p.group(2));
                last = p.end();
            }
            rest.append(body.substring(last));
            int end = close + "</function>".length();
            // 头与 </function> 之间只能是参数块；裸标签形态至少要有一个参数，免得误认普通标签
            if (rest.toString().isBlank() && (head.group(1) != null || !args.isEmpty())) {
                calls.add(new LocatedCall(head.start(), new ParsedCall(name, args.toString(), content.substring(head.start(), end), null)));
                from = end;
            } else {
                from = head.end();
            }
        }
        return calls;
    }

    /**
     * Qwen 另一种泄漏形态（office-tier1，2026-11-12 百炼 qwen3.7-flash 实录）：工具名当外层标签、参数各自成标签，
     * {@code <slide_write_notes><slideNumber>1</slideNumber><text>…</text></slide_write_notes>}，整轮只输出这一块，什么都没执行。
     * 只在三条都满足时当调用：外层名是已注册工具；子标签全是该工具的参数名（或别名）且至少一个；
     * 整段输出除这些块外只剩空白或 {@code <thinking>}。正文里夹带的 XML 片段一律不认。
     */
    private static final Pattern BARE_TOOL_CHILD = Pattern.compile("(?s)\\s*<([A-Za-z_]\\w*)>(.*?)</\\1>");

    private List<LocatedCall> bareToolTagCalls(String content) {
        if (toolRegistry == null || content == null || content.indexOf('<') < 0) return List.of();
        String visible = blankCodeSpans(THINKING_OR_TITLE.matcher(content).replaceAll(m -> " ".repeat(m.group().length())));
        List<LocatedCall> calls = new ArrayList<>();
        int cursor = 0;
        while (cursor < visible.length()) {
            while (cursor < visible.length() && Character.isWhitespace(visible.charAt(cursor))) cursor++;
            if (cursor >= visible.length()) break;
            Matcher head = TAG_HEAD.matcher(visible).region(cursor, visible.length());
            if (!head.lookingAt() || !head.group(1).isEmpty()) return List.of();
            String name = head.group(2);
            var tool = toolRegistry.resolve(name);
            if (tool.isEmpty() || tool.get().method() == null) return List.of();
            String closeTag = "</" + name + ">";
            int close = visible.indexOf(closeTag, head.end());
            if (close < 0) return List.of();
            java.util.Set<String> params = new java.util.HashSet<>();
            for (java.lang.reflect.Parameter prm : tool.get().method().getParameters()) params.add(prm.getName());
            com.fasterxml.jackson.databind.node.ObjectNode args = JSON.createObjectNode();
            Matcher child = BARE_TOOL_CHILD.matcher(content).region(head.end(), close);
            int pos = head.end();
            while (pos < close && child.region(pos, close).lookingAt()) {
                if (!params.contains(child.group(1))) return List.of();
                args.put(child.group(1), unescapeXml(child.group(2).strip()));
                pos = child.end();
            }
            if (args.isEmpty() || !content.substring(pos, close).isBlank()) return List.of();
            int end = close + closeTag.length();
            calls.add(new LocatedCall(cursor, new ParsedCall(name, args.toString(), content.substring(cursor, end), null)));
            cursor = end;
        }
        return calls;
    }

    private static String unescapeXml(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }

    /** 代码围栏 / 行内代码换成等长空白：偏移不变，里面的标签不被当成调用。 */
    private static String blankCodeSpans(String content) {
        Matcher m = CODE_SPAN.matcher(content);
        StringBuilder out = new StringBuilder(content);
        while (m.find()) {
            for (int i = m.start(); i < m.end(); i++) if (out.charAt(i) != '\n') out.setCharAt(i, ' ');
        }
        return out.toString();
    }

    /**
     * #1078: 部分模型把提问写成独立的自闭合标签。只恢复这一种别名，交给原分发、
     * 权限与 AskUserQuestion 校验/停机；不把任意 XML 标签变成工具。
     * 仅接受由协议块组成的输出：正文、示例容器、代码围栏内的标签不执行，普通 prose 也不猜。
     */
    private List<LocatedCall> bareAskUserCalls(String content) {
        List<LocatedCall> calls = new ArrayList<>();
        int cursor = 0;
        int processDepth = 0;
        while (cursor < content.length()) {
            if (Character.isWhitespace(content.charAt(cursor))) { cursor++; continue; }
            if (content.startsWith("<!--", cursor)) {
                int end = content.indexOf("-->", cursor + 4);
                if (end < 0) return List.of();
                cursor = end + 3;
                continue;
            }
            if (content.startsWith("```", cursor) || content.startsWith("~~~", cursor)) {
                char marker = content.charAt(cursor);
                int start = cursor;
                while (cursor < content.length() && content.charAt(cursor) == marker) cursor++;
                String fence = content.substring(start, cursor);
                int end = content.indexOf("\n" + fence, cursor);
                if (end < 0) return List.of();
                cursor = end + 1 + fence.length();
                continue;
            }
            if (content.startsWith("<ask_user>", cursor)) {
                BareAsk parsed = parameterAskArguments(content, cursor + 10);
                if (parsed == null) return List.of();
                calls.add(new LocatedCall(cursor, new ParsedCall("ask_user", parsed.argsJson(),
                        content.substring(cursor, parsed.end()))));
                cursor = parsed.end();
                continue;
            }
            if (content.startsWith("<ask_user", cursor)
                    && cursor + 9 < content.length()
                    && (Character.isWhitespace(content.charAt(cursor + 9)) || content.charAt(cursor + 9) == '/')) {
                BareAsk parsed = entityQuotedAskArguments(content, cursor + 9);
                if (parsed == null) parsed = bareAskArguments(content, cursor + 9);
                if (parsed == null) return List.of();
                String raw = content.substring(cursor, parsed.end());
                calls.add(new LocatedCall(cursor, new ParsedCall("ask_user",
                        parsed.argsJson(), raw)));
                cursor = parsed.end();
                continue;
            }
            Matcher tag = TAG_HEAD.matcher(content).region(cursor, content.length());
            if (!tag.lookingAt()) return List.of();
            String name = tag.group(2);
            boolean closing = !tag.group(1).isEmpty();
            if ("process".equals(name)) {
                processDepth += closing ? -1 : 1;
                if (processDepth < 0) return List.of();
                cursor = tag.end();
            } else {
                // thinking/final/示例/回答/原工具参数全部不透明，里面的 ask_user 不是请求。
                if (closing) return List.of();
                if (tag.group().endsWith("/>")) { cursor = tag.end(); continue; }
                String close = "</" + name + ">";
                int end = content.indexOf(close, tag.end());
                if (end < 0) return List.of();
                cursor = end + close.length();
            }
        }
        return processDepth == 0 ? calls : List.of();
    }

    // Only a complete parameter-style call at the same strict protocol boundary as
    // the self-closing alias is recoverable. Never scan prose or opaque containers.
    private BareAsk parameterAskArguments(String content, int cursor) {
        var args = JSON.createObjectNode();
        while (cursor < content.length()) {
            while (cursor < content.length() && Character.isWhitespace(content.charAt(cursor))) cursor++;
            if (content.startsWith("</ask_user>", cursor)) {
                return args.has("question") && !args.path("question").asText().isBlank()
                        ? new BareAsk(cursor + 11, args.toString()) : null;
            }
            if (!content.startsWith("<parameter=", cursor)) return null;
            int headEnd = content.indexOf('>', cursor);
            int end = content.indexOf("</parameter>", headEnd + 1);
            if (headEnd < 0 || end < 0) return null;
            String key = content.substring(cursor + 11, headEnd);
            if (!java.util.Set.of("question", "options", "header", "multi_select").contains(key)
                    || args.has(key)) return null;
            String value = content.substring(headEnd + 1, end).trim();
            try {
                if ("options".equals(key) || "multi_select".equals(key)) {
                    var node = JSON.readTree(value);
                    if (node == null || ("options".equals(key) ? !node.isArray() : !node.isBoolean())) return null;
                    args.set(key, node);
                } else args.put(key, value);
            } catch (java.io.IOException invalid) { return null; }
            cursor = end + 12;
        }
        return null;
    }

    private record BareAsk(int end, String argsJson) {}

    private static final Pattern ENTITY_QUOTED_HEAD =
            Pattern.compile("\\s+[a-z_]+\\s*=\\s*&(?:quot|#34|#39|apos);");

    /**
     * 属性引号被 HTML 转义（{@code question=&quot;…&quot;}）的自闭合形态：先整体反转义再走常规解析。
     * 结束位置按反转义后的 "/>" 折回原文偏移；不是该形态（或没有结束符）返回 null，交给常规路径。
     */
    private BareAsk entityQuotedAskArguments(String content, int cursor) {
        if (!ENTITY_QUOTED_HEAD.matcher(content).region(cursor, content.length()).lookingAt()) return null;
        int close = content.indexOf("/>", cursor);
        if (close < 0) return null;
        String slice = content.substring(cursor, close + 2);
        String decoded = slice.replace("&quot;", "\"").replace("&#34;", "\"")
                .replace("&#39;", "'").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
        BareAsk parsed = bareAskArguments(decoded, 0);
        if (parsed == null || parsed.end() != decoded.length()) return null;
        return new BareAsk(close + 2, parsed.argsJson());
    }

    /** 属性值与外层结束符用同一次扫描定位，值里的 <br/> 不是标签结束。
     * 不明确的参数走现有 question-required 错误反馈；未闭合的语法不猜边界。
     */
    private BareAsk bareAskArguments(String content, int cursor) {
        cn.hutool.json.JSONObject args = new cn.hutool.json.JSONObject();
        boolean valid = true;
        while (cursor < content.length()) {
            if (Character.isWhitespace(content.charAt(cursor))) { cursor++; continue; }
            if (content.startsWith("/>", cursor)) return new BareAsk(cursor + 2, valid ? args.toString() : "{}");
            Matcher attribute = ASK_ATTRIBUTE.matcher(content).region(cursor, content.length());
            if (!attribute.lookingAt()) return null;
            String key = attribute.group(1);
            if (!java.util.Set.of("question", "options", "header", "multi_select").contains(key)
                    || args.containsKey(key)) valid = false;
            char quote = attribute.group(2).charAt(0);
            int start = attribute.end();
            int end = start;
            String value;
            // options='[{...}]' 与 options="[{"label":...}]"：按JSON边界取整段，
            // 不让内部双引号误当外层属性终点。转义JSON字符串仍走正常引号分支。
            int jsonEnd = "options".equals(key) && start < content.length()
                    && content.charAt(start) == '[' ? findJsonLiteralEnd(content, start) : -1;
            if (jsonEnd >= 0 && jsonEnd < content.length() && content.charAt(jsonEnd) == quote) {
                value = content.substring(start, jsonEnd);
                end = jsonEnd;
            } else {
                while (end < content.length() && content.charAt(end) != quote) {
                    end += content.charAt(end) == '\\' ? 2 : 1;
                }
                if (end >= content.length()) return null;
                value = unquote(content.substring(start - 1, end + 1));
            }
            if ("options".equals(key)) {
                try {
                    var options = JSON.readTree(value);
                    if (options == null || !options.isArray()) valid = false;
                    else value = options.toString();
                } catch (Exception invalid) {
                    valid = false;
                }
            }
            if ("multi_select".equals(key) && !"true".equals(value) && !"false".equals(value)) valid = false;
            args.set(key, value);
            cursor = end + 1;
            if (cursor < content.length() && !Character.isWhitespace(content.charAt(cursor))
                    && !content.startsWith("/>", cursor)) return null;
        }
        return null;
    }

    /**
     * 把一个 tool_code 块拆成若干条顶层调用。
     *
     * <p>协议是「一个块放一个调用，要批量就连续输出多个块」（system_prompt.md）。
     * 模型偶尔会把两条塞进同一个块，而此前每个块只产出一个 ParsedCall、
     * extractStringArg 又只取每个参数名的第一次出现——第二条调用连痕迹都不留：
     * 没有 ParsedCall、没有报错、没有日志，模型看到第一条成功就当整件事做完了，
     * 用户要求的第二处修改根本没发生。
     *
     * <p><b>只有完全看得明白时才拆</b>：括号全程配平、引号成对、最后一条之后没有残留、
     * 每一条都是「工具名(...)」的形状。任何一处不确定就原样返回单条，行为与从前一致——
     * 拆错了会凭空多执行一个调用，比少执行一个更糟。
     */
    static List<String> splitStatements(String code) {
        List<String> single = List.of(code);
        // run_python 的 code 参数里什么都可能有；ctrl46 定界符格式压根不带括号
        if (code.startsWith("run_python(") || code.contains("run_python(code=")) return single;
        if (code.contains("<ctrl46>")) return single;

        final String tripleDouble = "\"\"\"";
        final String tripleSingle = "'''";
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        int i = 0;
        boolean seenOpen = false;
        while (i < code.length()) {
            char c = code.charAt(i);
            if (code.startsWith(tripleDouble, i) || code.startsWith(tripleSingle, i)) {
                String marker = code.startsWith(tripleDouble, i) ? tripleDouble : tripleSingle;
                int end = code.indexOf(marker, i + 3);
                if (end < 0) return single;
                i = end + 3;
                continue;
            }
            if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                boolean closed = false;
                while (i < code.length()) {
                    char q = code.charAt(i);
                    if (q == '\\') { i += 2; continue; }
                    if (q == quote) { i++; closed = true; break; }
                    i++;
                }
                if (!closed) return single;
                continue;
            }
            if (c == '(') {
                depth++;
                seenOpen = true;
                i++;
                continue;
            }
            if (c == ')') {
                depth--;
                if (depth < 0) return single;
                i++;
                if (depth == 0 && seenOpen) {
                    parts.add(code.substring(start, i).trim());
                    while (i < code.length()
                            && (Character.isWhitespace(code.charAt(i)) || code.charAt(i) == ';')) {
                        i++;
                    }
                    start = i;
                    seenOpen = false;
                }
                continue;
            }
            i++;
        }
        if (depth != 0) return single;
        if (start < code.length() && !code.substring(start).isBlank()) return single;
        if (parts.size() < 2) return single;
        for (String part : parts) {
            int paren = part.indexOf('(');
            if (paren <= 0 || !TOOL_NAME_HEAD.matcher(part.substring(0, paren).strip()).matches()) {
                return single;
            }
        }
        return parts;
    }

    ParsedCall parseSingle(String code) {
        // 1. JSON 风格整体参数：tool({"key":"value"})。形状锚死在首尾，先于 run_python 的专用提取，参数一个字不改
        String jsonArgs = tryExtractJsonObjectArgs(code);
        if (jsonArgs != null) {
            return new ParsedCall(resolveToolName(code), jsonArgs, code);
        }

        // 2. run_python 其次：其 code 参数内经常包含其他工具名，必须整体提取
        if (code.startsWith("run_python(") || code.contains("run_python(code=")) {
            String pythonCode = extractPythonCodeArg(code);
            cn.hutool.json.JSONObject args = new cn.hutool.json.JSONObject();
            args.set("code", pythonCode);
            return new ParsedCall("run_python", args.toString(), code);
        }

        // 3. 解析调用名：优先取括号前的函数名（含 xx.yy 前缀时取 yy）
        String toolName = resolveToolName(code);

        String quoteError = namedStringQuoteError(code, toolName);
        if (quoteError != null) {
            return new ParsedCall(toolName, null, code, quoteError);
        }

        // 4. 按目标工具的参数名逐个提取（支持多行/转义/三引号/ctrl46/无引号值）
        cn.hutool.json.JSONObject args = new cn.hutool.json.JSONObject();
        Optional<ToolRegistry.RegisteredTool> tool = toolRegistry.resolve(
                ToolRegistry.TOOL_NAME_ALIASES.getOrDefault(toolName, toolName));
        if (tool.isPresent()) {
            // Manifest tools have a schema instead of a Java method signature.
            List<String> params = tool.get().method() == null
                    ? new ArrayList<>(tool.get().spec().parameters().properties().keySet())
                    : java.util.Arrays.stream(tool.get().method().getParameters()).map(java.lang.reflect.Parameter::getName).toList();
            if (!code.contains("<ctrl46>")) {
                return parseRegisteredArguments(code, toolName, tool.get(), params);
            }
            for (String paramName : params) {
                String value = extractNullableStringArg(code, paramName);
                if (value == null) {
                    for (String alias : ToolRegistry.aliasesFor(paramName)) {
                        value = extractNullableStringArg(code, alias);
                        if (value != null) {
                            break;
                        }
                    }
                }
                if (value != null) {
                    args.set(paramName, schemaArgument(tool.get(), paramName, value));
                }
            }
            // 5. 位置参数兜底：doc_find_replace("合同", "协议", true) 这类无 key= 写法，
            //    按签名声明顺序映射到尚未命中的参数（跳过服务端注入参数，避免错位）
            List<String> positional = extractPositionalArgs(code, toolName);
            int posIdx = 0;
            for (String paramName : params) {
                if (posIdx >= positional.size()) {
                    break;
                }
                if ((tool.get().method() != null && ToolRegistry.isServerContextParam(paramName)) || args.containsKey(paramName)) {
                    continue;
                }
                args.set(paramName, schemaArgument(tool.get(), paramName, positional.get(posIdx++)));
            }
        } else {
            // 未注册工具（可能是插件或幻觉调用）：通用 key=value 提取，交由分发层判定
            args = cn.hutool.json.JSONUtil.parseObj(extractArgsAsJson(code));
        }
        return new ParsedCall(toolName, args.toString(), code);
    }

    /** Read named values only at argument boundaries, never inside another value. */
    private ParsedCall parseRegisteredArguments(String code, String toolName,
            ToolRegistry.RegisteredTool tool, List<String> params) {
        var names = new java.util.HashSet<>(params);
        for (String param : params) names.addAll(ToolRegistry.aliasesFor(param));
        boolean moveFiles = "move_files".equals(ToolRegistry.TOOL_NAME_ALIASES.getOrDefault(toolName, toolName));
        if (moveFiles) names.addAll(com.checkba.service.ai.tools.MoveFilesArgs.extraNames());
        var named = new java.util.LinkedHashMap<String, String>();
        List<String> positional = new ArrayList<>();
        String bareName = null;
        for (String token : splitTopLevelArgs(code, toolName)) {
            String trimmed = token.stripLeading();
            Matcher match = NAMED_ARG_TOKEN_PATTERN.matcher(trimmed);
            if (match.find()) {
                String key = trimmed.substring(0, trimmed.indexOf('=')).strip();
                if (!names.contains(key) || named.containsKey(key)) {
                    return new ParsedCall(toolName, null, code, com.checkba.service.LangText.of(
                            "Error: 工具参数名未知或重复；请用带引号的字符串或 JSON 对象明确正文与参数边界，未执行操作。",
                            "Error: unknown or duplicate tool argument; use quoted strings or a JSON object to separate text from arguments. No operation was executed."));
                }
                String value = trimmed.substring(match.end()).stripLeading();
                named.put(key, value);
                // Bare prose can contain commas, spaces and line breaks. Its continuation
                // must never be rebound to an omitted positional argument (e.g. page/layout).
                bareName = !value.isEmpty() && value.charAt(0) != '\"' && value.charAt(0) != '\''
                        && value.charAt(0) != '[' && value.charAt(0) != '{' ? key : null;
            } else if (bareName != null) {
                named.put(bareName, named.get(bareName) + "," + token);
            } else if (!trimmed.isEmpty()) {
                positional.add(unquote(trimmed.strip()));
            }
        }
        cn.hutool.json.JSONObject args = new cn.hutool.json.JSONObject();
        for (String param : params) {
            String value = named.get(param);
            if (value == null) {
                for (String alias : ToolRegistry.aliasesFor(param)) {
                    if (named.containsKey(alias)) { value = named.get(alias); break; }
                }
            }
            if (value != null) args.set(param, schemaArgument(tool, param, unquote(value.strip())));
        }
        if (moveFiles) {
            // move_files 常见的自造参数名原样带过去，由 MoveFilesArgs.fold 在分发时折成 movesJson
            for (var e : named.entrySet()) {
                if (!args.containsKey(e.getKey()) && !params.contains(e.getKey())) {
                    args.set(e.getKey(), unquote(e.getValue().strip()));
                }
            }
        }
        int index = 0;
        for (String param : params) {
            if (index >= positional.size()) break;
            if ((tool.method() != null && ToolRegistry.isServerContextParam(param)) || args.containsKey(param)) continue;
            args.set(param, schemaArgument(tool, param, positional.get(index++)));
        }
        return new ParsedCall(toolName, args.toString(), code);
    }

    private Object schemaArgument(ToolRegistry.RegisteredTool tool, String name, String value) {
        if (tool.method() == null) {
            var schema = tool.spec().parameters().properties().get(name);
            if (!(schema instanceof dev.langchain4j.model.chat.request.json.JsonStringSchema)
                    && !(schema instanceof dev.langchain4j.model.chat.request.json.JsonEnumSchema)) {
                try { return JSON.readValue(value, Object.class); }
                catch (java.io.IOException ignored) { /* the schema validator rejects an invalid typed value */ }
            }
        }
        return value;
    }

    /**
     * 解析工具名：括号前的标识符精确匹配注册表；失败则按最长工具名扫描
     * （兼容 print(legal_tools.search_web(...)) 之类的包裹写法）。
     */
    private String resolveToolName(String code) {
        String leading = parseLeadingName(code);
        String aliased = ToolRegistry.TOOL_NAME_ALIASES.getOrDefault(leading, leading);
        if (toolRegistry.hasTool(aliased)) {
            return leading;
        }
        List<String> namesLongestFirst = toolRegistry.toolNamesLongestFirst();
        for (String name : namesLongestFirst) {
            if (code.contains(name + "(")) {
                return name;
            }
        }
        // 别名工具没有注册实体也允许命中（如 search_laws）
        for (String alias : ToolRegistry.TOOL_NAME_ALIASES.keySet()) {
            if (code.contains(alias + "(")) {
                return alias;
            }
        }
        // 最后兜底：无括号写法（如 Gemini 的 tool{key:<ctrl46>v<ctrl46>}），纯 contains 匹配
        for (String name : namesLongestFirst) {
            if (code.contains(name)) {
                return name;
            }
        }
        return leading;
    }

    private String parseLeadingName(String code) {
        if (code == null) {
            return "";
        }
        int paren = code.indexOf('(');
        if (paren == -1) {
            return code.trim();
        }
        String head = code.substring(0, paren).trim();
        int dot = head.lastIndexOf('.');
        return dot != -1 ? head.substring(dot + 1).trim() : head;
    }

    /** Reject ambiguous named strings before extraction can silently accept a prefix. */
    private String namedStringQuoteError(String code, String toolName) {
        for (String token : splitTopLevelArgs(code, toolName)) {
            String trimmed = token.strip();
            Matcher named = NAMED_ARG_TOKEN_PATTERN.matcher(trimmed);
            if (!named.find()) continue;
            String value = trimmed.substring(named.end()).strip();
            if (value.startsWith("\"\"\"") || value.startsWith("'''")) continue;
            if (value.isEmpty() || (value.charAt(0) != '"' && value.charAt(0) != '\'')) continue;
            char quote = value.charAt(0);
            boolean escaped = false;
            int end = -1;
            for (int i = 1; i < value.length(); i++) {
                char c = value.charAt(i);
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == quote) { end = i; break; }
            }
            if (end < 0 || !value.substring(end + 1).isBlank()) {
                return "Error: invalid quoted tool argument. Escape inner matching quotes or use a well-formed JSON object; no operation was executed.";
            }
        }
        return null;
    }

    private static final Pattern NAMED_ARG_TOKEN_PATTERN = Pattern.compile("^[A-Za-z_]\\w*\\s*=(?!=)");

    /**
     * 提取调用中的位置参数（不带 key= 的实参），按出现顺序返回还原后的字符串值。
     * 供 {@link #parseSingle} 在命名参数提取后做签名顺序映射兜底。
     */
    private List<String> extractPositionalArgs(String code, String toolName) {
        List<String> positional = new ArrayList<>();
        for (String token : splitTopLevelArgs(code, toolName)) {
            String trimmed = token.trim();
            if (trimmed.isEmpty() || NAMED_ARG_TOKEN_PATTERN.matcher(trimmed).find()) {
                continue;
            }
            positional.add(unquote(trimmed));
        }
        return positional;
    }

    /**
     * 把 toolName(...) 括号内的实参按顶层逗号切分（引号内与嵌套括号内的逗号不切）。
     * 优先定位 toolName( 之后的括号，兼容 print(tool(...)) 包裹写法。
     */
    private List<String> splitTopLevelArgs(String code, String toolName) {
        List<String> tokens = new ArrayList<>();
        int start = code.indexOf(toolName + "(");
        if (start != -1) {
            start += toolName.length() + 1;
        } else {
            start = code.indexOf('(');
            if (start == -1) {
                return tokens;
            }
            start += 1;
        }
        int depth = 1;
        char quote = 0;
        boolean escaped = false;
        StringBuilder cur = new StringBuilder();
        for (int i = start; i < code.length(); i++) {
            char c = code.charAt(i);
            if (quote == 0 && (code.startsWith("\"\"\"", i) || code.startsWith("'''", i))) {
                String marker = code.substring(i, i + 3);
                int end = code.indexOf(marker, i + 3);
                if (end < 0) { cur.append(code.substring(i)); break; }
                cur.append(code, i, end + 3);
                i = end + 2;
                continue;
            }
            if (quote != 0) {
                cur.append(c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
                cur.append(c);
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
                cur.append(c);
            } else if (c == ')' || c == ']' || c == '}') {
                depth--;
                if (depth == 0) {
                    break;
                }
                cur.append(c);
            } else if (c == ',' && depth == 1) {
                tokens.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.toString().trim().isEmpty()) {
            tokens.add(cur.toString());
        }
        return tokens;
    }

    /**
     * 还原单个实参字面量：三引号原样取内、单/双引号解转义（\n \t \r）、无引号原样返回。
     */
    private String unquote(String token) {
        for (String triple : new String[]{"\"\"\"", "'''"}) {
            if (token.length() >= 6 && token.startsWith(triple) && token.endsWith(triple)) {
                return token.substring(3, token.length() - 3);
            }
        }
        if (token.length() >= 2) {
            char first = token.charAt(0);
            if ((first == '"' || first == '\'') && token.charAt(token.length() - 1) == first) {
                StringBuilder sb = new StringBuilder();
                boolean escaped = false;
                for (int i = 1; i < token.length() - 1; i++) {
                    char c = token.charAt(i);
                    if (escaped) {
                        if (c == 'n') sb.append('\n');
                        else if (c == 't') sb.append('\t');
                        else if (c == 'r') sb.append('\r');
                        else sb.append(c);
                        escaped = false;
                    } else if (c == '\\') {
                        escaped = true;
                    } else {
                        sb.append(c);
                    }
                }
                return sb.toString();
            }
        }
        return token;
    }

    /**
     * JSON 风格调用：{@code tool({...})} → 直接返回 {@code {...}}；不是该风格返回 null。
     *
     * <p>必须锚定到「工具名紧跟左括号」「右花括号收在调用末尾」这个形状。此前用
     * {@code indexOf("({")} / {@code lastIndexOf("})")} 在整段文本里找，参数值里
     * 只要出现一对 {@code ({ ... })}——正文引用代码、字典字面量、一句
     * 「helper({k: 1})」都算——就会被整体当成参数对象返回，真正的命名参数全部丢失。
     * 而 hutool 的 JSON 解析对无引号键很宽容，所以连兜底 catch 都不会兜住，
     * 工具拿着一组凭空捏造的参数照常执行，全程零报错。
     */
    private String tryExtractJsonObjectArgs(String code) {
        String trimmed = code.strip();
        // 允许末尾的分号（模型偶尔按 JS 习惯加）
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).strip();
        }
        if (!trimmed.endsWith(")")) return null;
        int paren = trimmed.indexOf('(');
        if (paren <= 0) return null;
        // 左括号之前必须整段都是工具名（允许 xx.yy 前缀），中间不许夹别的东西
        String head = trimmed.substring(0, paren).strip();
        if (!TOOL_NAME_HEAD.matcher(head).matches()) return null;
        String inner = trimmed.substring(paren + 1, trimmed.length() - 1).strip();
        if (!inner.startsWith("{") || !inner.endsWith("}")) return null;
        try {
            return cn.hutool.json.JSONUtil.parseObj(inner).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static final java.util.regex.Pattern TOOL_NAME_HEAD =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_.]*");

    /**
     * 从 start（指向 '[' 或 '{'）起按括号深度扫到配对的闭括号，返回闭括号之后的下标；
     * 引号内的内容（含转义）不参与计数。找不到配对时返回 -1，由调用方退回旧规则。
     */
    static int findJsonLiteralEnd(String code, int start) {
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        for (int i = start; i < code.length(); i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '[' || c == '{') {
                depth++;
            } else if (c == ']' || c == '}') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
        }
        return -1;
    }

    /**
     * 从代码文本中提取字符串参数值。
     * 处理顺序：ctrl46 定界符 → 三引号 → 单/双引号（含转义）→ 无引号值。
     */
    String extractStringArg(String code, String key) {
        String value = extractNullableStringArg(code, key);
        return value != null ? value : "";
    }

    /** null 表示未提供参数；显式空串仍是有效值（例如 replaceText="" 表示删除）。 */
    private String extractNullableStringArg(String code, String key) {
        try {
            // <ctrl46> 定界符格式：key:<ctrl46>value<ctrl46> 或 key=<ctrl46>value<ctrl46>
            String ctrlDelimiter = "<ctrl46>";
            for (String sep : new String[]{":", "="}) {
                int keyStart = code.indexOf(key + sep + ctrlDelimiter);
                if (keyStart != -1) {
                    int valueStart = keyStart + key.length() + sep.length() + ctrlDelimiter.length();
                    int valueEnd = code.indexOf(ctrlDelimiter, valueStart);
                    if (valueEnd != -1) {
                        return code.substring(valueStart, valueEnd);
                    }
                    int commaEnd = code.indexOf(",", valueStart);
                    int braceEnd = code.indexOf("}", valueStart);
                    int end = Math.min(commaEnd != -1 ? commaEnd : Integer.MAX_VALUE,
                            braceEnd != -1 ? braceEnd : Integer.MAX_VALUE);
                    return end != Integer.MAX_VALUE
                            ? code.substring(valueStart, end).trim()
                            : code.substring(valueStart).trim();
                }
            }

            // Python 三引号：key="""...""" 或 key='''...'''
            for (String quote : new String[]{"\"\"\"", "'''"}) {
                int tripleStart = code.indexOf(key + "=" + quote);
                if (tripleStart != -1) {
                    int valueStart = tripleStart + key.length() + 1 + quote.length();
                    int valueEnd = code.indexOf(quote, valueStart);
                    return valueEnd != -1 ? code.substring(valueStart, valueEnd) : code.substring(valueStart);
                }
            }

            // 单/双引号（逐字符扫描处理转义）
            int keyStart = code.indexOf(key + "=\"");
            char quoteChar = '"';
            if (keyStart == -1) {
                keyStart = code.indexOf(key + "='");
                quoteChar = '\'';
            }

            // 无引号值：key=123 / key=true
            if (keyStart == -1) {
                int unquotedStart = code.indexOf(key + "=");
                if (unquotedStart != -1) {
                    int valueStart = unquotedStart + key.length() + 1;
                    if (valueStart < code.length()) {
                        char firstChar = code.charAt(valueStart);
                        // 裸 JSON 字面量：key=[{...},{...}] / key={...}（dev-board#393）。
                        // Kimi K3 会在「带引号转义」与「裸数组」两种写法间随机切换，
                        // 后者若按下面的标量规则扫到第一个逗号就截断，todo_write 拿到
                        // 半截 JSON、模型收到「传参格式错误」再试一轮再错一轮。
                        // 这里按括号深度取到配对的闭括号（字符串内的逗号/括号不算）。
                        if (firstChar == '[' || firstChar == '{') {
                            int literalEnd = findJsonLiteralEnd(code, valueStart);
                            if (literalEnd > valueStart) {
                                return code.substring(valueStart, literalEnd);
                            }
                        }
                        if (firstChar != '"' && firstChar != '\'') {
                            int valueEnd = valueStart;
                            while (valueEnd < code.length()) {
                                char c = code.charAt(valueEnd);
                                if (c == ',' || c == ')' || c == ' ' || c == '\n' || c == '\t') break;
                                valueEnd++;
                            }
                            if (valueEnd > valueStart) {
                                return code.substring(valueStart, valueEnd).trim();
                            }
                        }
                    }
                }
                return null;
            }

            int valueStart = keyStart + key.length() + 2;
            if (valueStart >= code.length()) {
                return null;
            }
            StringBuilder value = new StringBuilder();
            boolean escaped = false;
            for (int i = valueStart; i < code.length(); i++) {
                char c = code.charAt(i);
                if (escaped) {
                    if (c == 'n') value.append('\n');
                    else if (c == 't') value.append('\t');
                    else if (c == 'r') value.append('\r');
                    else value.append(c);
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quoteChar) {
                    return value.toString();
                } else {
                    value.append(c);
                }
            }
            return value.toString();
        } catch (Exception e) {
            log.warn("Failed to extract arg {} from code {}", key,
                    LogSafe.chars(code));
            return null;
        }
    }

    /**
     * 提取 run_python(code='...') 的多行代码参数（处理转义与结尾判定）。
     */
    String extractPythonCodeArg(String input) {
        if (input == null) {
            return "";
        }
        try {
            int codeStart = input.indexOf("run_python(code=");
            if (codeStart == -1) {
                codeStart = input.indexOf("run_python(code =");
            }
            if (codeStart == -1) {
                // run_python("...") 无 code= 前缀时退化为第一个引号串
                return extractStringArg(input, "code");
            }
            int quoteStart = input.indexOf('=', codeStart) + 1;
            while (quoteStart < input.length() && Character.isWhitespace(input.charAt(quoteStart))) {
                quoteStart++;
            }
            if (quoteStart >= input.length()) {
                return "";
            }
            char quoteChar = input.charAt(quoteStart);
            if (quoteChar != '\'' && quoteChar != '"') {
                return "";
            }
            int quoteEnd = quoteStart + 1;
            boolean escaped = false;
            while (quoteEnd < input.length()) {
                char c = input.charAt(quoteEnd);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quoteChar) {
                    int afterQuote = quoteEnd + 1;
                    while (afterQuote < input.length() && Character.isWhitespace(input.charAt(afterQuote))) {
                        afterQuote++;
                    }
                    if (afterQuote >= input.length() || input.charAt(afterQuote) == ')') {
                        break;
                    }
                }
                quoteEnd++;
            }
            if (quoteEnd >= input.length()) {
                return "";
            }
            String extracted = input.substring(quoteStart + 1, quoteEnd);
            extracted = extracted.replace("\\n", "\n");
            extracted = extracted.replace("\\t", "\t");
            extracted = extracted.replace("\\'", "'");
            extracted = extracted.replace("\\\"", "\"");
            extracted = extracted.replace("\\\\", "\\");
            return extracted;
        } catch (Exception e) {
            log.warn("Failed to extract Python code from: {}", LogSafe.chars(input), LogSafe.trace(e));
            return "";
        }
    }

    /**
     * 通用参数提取：method(k1="v1", k2=123, k3=true) → {"k1":"v1","k2":123,"k3":true}。
     * 用于未注册工具（插件懒加载前/幻觉调用）的兜底。
     */
    String extractArgsAsJson(String code) {
        try {
            int start = code.indexOf('(');
            int end = code.lastIndexOf(')');
            if (start == -1 || end == -1 || end <= start) {
                return "{}";
            }
            String argsStr = code.substring(start + 1, end).trim();
            if (argsStr.isEmpty()) {
                return "{}";
            }
            cn.hutool.json.JSONObject json = new cn.hutool.json.JSONObject();

            Pattern stringPattern = Pattern.compile("(\\w+)\\s*=\\s*\"([^\"]*)\"");
            Matcher stringMatcher = stringPattern.matcher(argsStr);
            while (stringMatcher.find()) {
                json.set(stringMatcher.group(1), stringMatcher.group(2));
            }

            Pattern unquotedPattern = Pattern.compile("(\\w+)\\s*=\\s*([^,\"\\)]+)");
            Matcher unquotedMatcher = unquotedPattern.matcher(argsStr);
            while (unquotedMatcher.find()) {
                String key = unquotedMatcher.group(1).trim();
                String value = unquotedMatcher.group(2).trim();
                if (json.containsKey(key)) {
                    continue;
                }
                if ("true".equalsIgnoreCase(value)) {
                    json.set(key, true);
                } else if ("false".equalsIgnoreCase(value)) {
                    json.set(key, false);
                } else {
                    try {
                        json.set(key, Integer.parseInt(value));
                    } catch (NumberFormatException e1) {
                        try {
                            json.set(key, Double.parseDouble(value));
                        } catch (NumberFormatException e2) {
                            json.set(key, value);
                        }
                    }
                }
            }
            return json.toString();
        } catch (Exception e) {
            log.warn("Failed to parse tool args from code: {}", LogSafe.chars(code), LogSafe.trace(e));
            return "{}";
        }
    }
}
