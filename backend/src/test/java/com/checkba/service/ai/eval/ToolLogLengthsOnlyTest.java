// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.service.ai.tools.AgentToolComponent;
import com.checkba.util.CapturedLogs;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 逐个调用全部内置工具，每个文字参数（含列表与只该有几种取值的）都埋一个独特字串：不管执行成败，日志里都不许出现它。 */
class ToolLogLengthsOnlyTest {

    private static final String MARK = "独特字串QX7319";

    /** 只该有几种取值的参数（动作、范围、对齐方式……）：另跑几遍给它们正常取值，好走到后面的分支。模型什么都能填，所以同样埋字串查一遍。 */
    private static final Set<String> FIXED_VALUES = Set.of(
            "action", "alignment", "anchorId", "apiName", "axis", "before", "borders", "breakType", "byColumn",
            "chartType", "commentId", "depth", "dueDate", "dueTime", "field", "format", "from", "id", "kind",
            "lineSpacing", "lineSpacingMode", "mode", "modelId", "op", "orientation", "paperSize", "part",
            "planId", "pluginId", "position", "preset", "projectId", "rule", "scope", "serviceProjectId",
            "shapeId", "shapeType", "slot", "start", "startDate", "status", "styleBuiltIn", "target", "to",
            "type", "unit");

    /** 会真的起外部进程的不跑。 */
    private static final Set<String> SKIPPED = Set.of("run_python");

    static String text(ILoggingEvent e) {
        IThrowableProxy t = e.getThrowableProxy();
        return e.getFormattedMessage() + (t == null ? "" : "\n" + ThrowableProxyUtil.asString(t));
    }

    @Test
    void noToolLogsItsFreeTextArguments() throws Exception {
        Logger app = (Logger) LoggerFactory.getLogger("com.checkba");
        Level previous = app.getLevel();
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        app.setLevel(Level.TRACE);
        app.addAppender(logs);
        List<String> leaks = new ArrayList<>();
        Set<String> logged = new java.util.TreeSet<>();
        try {
            for (AgentToolComponent bean : RealToolBeans.instantiateAll()) {
                for (Method m : bean.getClass().getDeclaredMethods()) {
                    if (!m.isAnnotationPresent(Tool.class) || SKIPPED.contains(m.getName())) continue;
                    logs.list.clear();
                    m.setAccessible(true);
                    for (String fixed : new String[]{MARK, CapturedLogs.ENGLISH, "keyword", null}) { // law_search 按 mode 分两条日志
                        try {
                            m.invoke(bean, arguments(m, fixed, CapturedLogs.ENGLISH.equals(fixed) ? fixed : MARK));
                        } catch (InvocationTargetException missingDependency) {
                            // 依赖都是空的，多数工具记完第一行就停；这里只看日志
                        }
                    }
                    for (ILoggingEvent e : List.copyOf(logs.list)) {
                        logged.add(m.getName());
                        if (text(e).contains(MARK) || text(e).contains(CapturedLogs.ENGLISH)) leaks.add(m.getName() + ": " + e.getFormattedMessage());
                    }
                }
            }
        } finally {
            app.detachAppender(logs);
            logs.stop();
            app.setLevel(previous);
        }
        assertEquals(List.of(), leaks, String.join("\n", leaks));
        assertTrue(logged.containsAll(Set.of("search_web", "search_project_files", "doc_find_text", "law_search",
                "office_excel_search", "office_excel_replace", "qichacha_query", "read_file", "extract_file_text", "rename_project_file", "browse_url", "task_create")),
                "these tools did log: " + logged);
    }

    /** 工具抛出的异常说明里带着内容：登记处记异常时只留类型与位置，回给模型的话不变。 */
    public static class FailingTool implements AgentToolComponent {
        @Tool("fail")
        public String fail_with_content(@dev.langchain4j.agent.tool.P("v") String v) {
            throw new IllegalStateException("not found: " + v, new java.nio.file.NoSuchFileException(v));
        }
    }

    @Test
    void aFailingToolDoesNotPutItsMessageInTheLog() {
        var registry = new com.checkba.service.ai.ToolRegistry(List.of(new FailingTool()),
                new com.checkba.service.ai.PluginService(), new com.checkba.service.ai.ClientCapabilityService());
        registry.init();
        Logger app = (Logger) LoggerFactory.getLogger("com.checkba");
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        app.addAppender(logs);
        try {
            var result = registry.execute("fail_with_content", "{\"v\":\"" + MARK + "\"}", null);
            assertTrue(result.output().contains(MARK), result.output());
            registry.execute("fail_with_content", "{\"v\":\"" + MARK, null);
        } finally {
            app.detachAppender(logs);
            logs.stop();
        }
        List<String> all = logs.list.stream().map(ToolLogLengthsOnlyTest::text).toList();
        assertTrue(all.stream().anyMatch(t -> t.contains("execution failed") && t.contains("IllegalStateException")
                && t.contains("NoSuchFileException")), String.join("\n", all));
        assertTrue(all.stream().noneMatch(t -> t.contains(MARK)), String.join("\n", all));
        String badArgs = "Failed to parse the args of tool 'fail_with_content' as JSON: [" + ("{\"v\":\"" + MARK).length() + " chars], JSONException, endsWithBrace=false";
        assertTrue(all.stream().anyMatch(t -> t.startsWith(badArgs)), String.join("\n", all));
    }

    /** 真编排器跑一轮：提问、原生与文字两种工具调用的参数、工具返回、回答、回答自带的标题里都埋了字串。 */
    @Test
    void aWholeTurnLogsNoContent() throws Exception {
        EvalCase c = new EvalCase();
        c.id = "log-lengths-only";
        c.mode = "AGENT";
        c.userInput = "请查一下" + MARK + "的违约责任";
        c.toolStubs = java.util.Map.of("query_memory", "[decision] " + MARK, "law_search", "Error: " + MARK);
        EvalCase.NativeCall call = new EvalCase.NativeCall();
        call.name = "query_memory";
        call.arguments = java.util.Map.of("query", MARK);
        EvalCase.Turn nativeTurn = new EvalCase.Turn();
        nativeTurn.toolCalls = List.of(call);
        EvalCase.Turn xmlTurn = new EvalCase.Turn();
        xmlTurn.text = "<process name=\"查\"><tool_code>law_search(query=\"" + MARK + "\")</tool_code></process>";
        EvalCase.Turn answer = new EvalCase.Turn();
        answer.text = "<title>" + MARK + "</title><final>结论：" + MARK + "</final>";
        c.turns = List.of(nativeTurn, xmlTurn, answer);

        Logger app = (Logger) LoggerFactory.getLogger("com.checkba");
        Level previous = app.getLevel();
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        app.setLevel(Level.TRACE);
        app.addAppender(logs);
        String out;
        try {
            EvalHarness.RunResult result = EvalHarness.run(c);
            assertTrue(result.lastAssistantMessage().orElse("").contains(MARK), "the answer itself is saved in full");
            assertTrue(result.folderRenames().isEmpty(), "AI <title> must not rename conversation folder");
            out = List.copyOf(logs.list).stream().map(ToolLogLengthsOnlyTest::text)
                    .collect(java.util.stream.Collectors.joining("\n"));
        } finally {
            app.detachAppender(logs);
            logs.stop();
            app.setLevel(previous);
        }
        String leaked = out.lines().filter(l -> l.contains(MARK))
                .collect(java.util.stream.Collectors.joining("\n"));
        assertEquals("", leaked);
        for (String line : List.of("Agent Loop Started", "Detected Native Tool Requests", "Parsed XML tool", "Response completed for",
                "Agent Loop Finished for")) {
            assertTrue(out.contains(line), line + " is still logged\n" + out);
        }
    }

    private static Object[] arguments(Method m, String fixed, String free) {
        Parameter[] params = m.getParameters();
        Object[] args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            Class<?> t = params[i].getType();
            args[i] = t == String.class ? (FIXED_VALUES.contains(params[i].getName()) ? fixed : free)
                    : t == Long.class || t == long.class ? (Object) 41L
                    : t == Integer.class || t == int.class ? (Object) 1
                    : t == boolean.class ? (Object) false
                    : t == double.class ? (Object) 1d
                    : t == List.class ? List.of(free)
                    : t == java.util.Map.class ? java.util.Map.of(free, free)
                    : t == String[].class ? new String[]{free} : null;
        }
        return args;
    }
}
