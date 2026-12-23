// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ai.tools.AskUserTools;
import com.checkba.service.ai.tools.ToolContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ask_user（dev-board#868）的注册与参数口径：工具在注册表里、参数形状对、校验失败回 Error、
 * 事件载荷与落库标记是同一份数据。
 */
@DisplayName("ask_user：注册、校验、事件载荷与落库标记")
class AskUserQuestionTest {

    private static final String OPTIONS = "[{\"label\":\"删除混入的审查报告\",\"description\":\"只删第 12-21 段\"},"
            + "{\"label\":\"清理格式\",\"description\":\"统一字体，删 \\\"多余\\\" 空行\"},\"接受全部修订\"]";

    // ---------- 注册 ----------

    private static ToolRegistry registry() {
        ToolRegistry r = new ToolRegistry(List.of(new AskUserTools()), new PluginService(),
                new ClientCapabilityService());
        r.init();
        return r;
    }

    @Test
    void askUserIsRegisteredAndOfferedWithTheDocumentedParameters() {
        ToolSpecification spec = registry().getAllSpecifications().stream()
                .filter(s -> AskUserQuestion.TOOL_NAME.equals(s.name()))
                .findFirst().orElse(null);
        assertNotNull(spec, "ask_user 必须下发给模型");
        String params = String.valueOf(spec.parameters());
        for (String p : List.of("question", "options", "multi_select", "header")) {
            assertTrue(params.contains(p), "缺参数 " + p + ": " + params);
        }
        assertTrue(spec.description().contains("何时不用"), "描述必须同时给出「不要问」的判据");
    }

    @Test
    void askUserIsVisibleInEveryClientCapability() {
        ClientCapabilityService caps = new ClientCapabilityService();
        ToolRegistry r = new ToolRegistry(List.of(new AskUserTools()), new PluginService(), caps);
        r.init();
        for (String cap : List.of("lowa", "office", "none")) {
            caps.record("conv-" + cap, cap, "word");
            assertTrue(r.getAllSpecifications("conv-" + cap).stream()
                            .anyMatch(s -> AskUserQuestion.TOOL_NAME.equals(s.name())),
                    cap + " 会话里 ask_user 必须可见");
        }
    }

    @Test
    void askUserIsCoreInProgressiveDisclosure() {
        assertEquals("core", new ToolDisclosurePolicy(true).categoryOf(AskUserQuestion.TOOL_NAME));
    }

    /** 走查（dev-board#2588）：让律师选案件时，选项说明里只有「案件ID 5」。 */
    @Test
    void optionsNameTheMatterAndNeverShowItsId() {
        AskUserQuestion q = AskUserQuestion.of("给哪个案件设？（案件 ID：5 或另一个）", "[{\"label\":\"只设衡川重工买卖合同纠纷\",\"description\":\"案件ID 5\"},"
                + "{\"label\":\"砚川物流仓库租赁（案件 ID：6）\",\"description\":\"matter ID: 6, lease\"},"
                + "{\"label\":\"matterId=7\",\"description\":\"李四案\"}]", null, null, "a");
        assertEquals(List.of(new AskUserQuestion.Option("只设衡川重工买卖合同纠纷", ""),
                new AskUserQuestion.Option("砚川物流仓库租赁", "lease"), new AskUserQuestion.Option("李四案", "")), q.options());
        assertFalse((q.toMarkup() + q.toEventJson()).matches("(?is).*(案件|matter)\\s*ID.*"), q.toMarkup());
        // 只有编号、说不出名字的选项：让模型写上案件名重发
        assertThrows(IllegalArgumentException.class, () -> AskUserQuestion.of("哪个？", "[\"案件ID 5\",\"案件ID 6\"]", null, null, "a"));
        // 不是内部编号的说明一字不动
        assertEquals("案件身份：原告，2026-05-01 立案", AskUserQuestion.of("哪个？",
                "[{\"label\":\"甲\",\"description\":\"案件身份：原告，2026-05-01 立案\"},\"乙\"]", null, null, "a").options().get(0).description());
    }

    @Test
    void toolReturnsOkForValidArgumentsAndErrorForInvalidOnes() {
        ToolRegistry r = registry();
        ToolContext ctx = new ToolContext(1L, "conv-1", 7L, null, List.of());
        ToolRegistry.ToolResult ok = r.execute(AskUserQuestion.TOOL_NAME,
                "{\"question\":\"清理指什么？\",\"options\":" + OPTIONS + "}", ctx);
        assertTrue(ok.success(), ok.output());
        assertTrue(ok.output().startsWith("OK:"));

        ToolRegistry.ToolResult oneOption = r.execute(AskUserQuestion.TOOL_NAME,
                "{\"question\":\"清理指什么？\",\"options\":[\"只有一个\"]}", ctx);
        assertFalse(oneOption.success(), "只给一个选项必须判失败，让模型改参数重发");
        assertTrue(oneOption.output().startsWith("Error:"));

        ToolRegistry.ToolResult noQuestion = r.execute(AskUserQuestion.TOOL_NAME, "{\"question\":\"  \"}", ctx);
        assertFalse(noQuestion.success());
    }

    // ---------- 校验 ----------

    @Test
    void optionsAcceptStringsObjectsAndNativeArrays() {
        AskUserQuestion q = AskUserQuestion.of("清理指什么？", OPTIONS, false, "清理范围", "ask-1");
        assertEquals(3, q.options().size());
        assertEquals("删除混入的审查报告", q.options().get(0).label());
        assertEquals("只删第 12-21 段", q.options().get(0).description());
        assertEquals("接受全部修订", q.options().get(2).label());
        assertEquals("", q.options().get(2).description());

        // 原生 function call 里模型把数组直接放进参数：ToolRegistry/编排器看到的是 JSON 数组
        AskUserQuestion fromArgs = AskUserQuestion.fromArgsJson(
                "{\"question\":\"清理指什么？\",\"options\":[\"A\",\"B\"],\"multi_select\":true}", "ask-2");
        assertEquals(2, fromArgs.options().size());
        assertTrue(fromArgs.multiSelect());
    }

    @Test
    void rejectsSingleOptionTooManyOptionsAndDuplicates() {
        assertThrows(IllegalArgumentException.class, () -> AskUserQuestion.of("q", "[\"A\"]", false, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> AskUserQuestion.of("q", "[\"A\",\"B\",\"C\",\"D\",\"E\"]", false, null, null));
        assertThrows(IllegalArgumentException.class, () -> AskUserQuestion.of("q", "[\"A\",\"A\"]", false, null, null));
        assertThrows(IllegalArgumentException.class, () -> AskUserQuestion.of("q", "A|B", false, null, null));
        assertThrows(IllegalArgumentException.class, () -> AskUserQuestion.of("", "[\"A\",\"B\"]", false, null, null));
    }

    @Test
    void modelWrittenOtherOptionIsDroppedBecauseTheUiAlwaysAddsOne() {
        AskUserQuestion q = AskUserQuestion.of("q", "[\"A\",\"B\",\"其他\",\"Other\"]", false, null, null);
        assertEquals(List.of("A", "B"), q.options().stream().map(AskUserQuestion.Option::label).toList());
    }

    @Test
    void openQuestionHasNoOptionsAndIgnoresMultiSelect() {
        AskUserQuestion q = AskUserQuestion.of("案号是多少？", null, true, null, null);
        assertTrue(q.options().isEmpty());
        assertFalse(q.multiSelect(), "没有选项时多选无意义");
    }

    @Test
    void headerIsTruncatedNotRejected() {
        AskUserQuestion q = AskUserQuestion.of("q", null, false, "一个非常非常非常非常非常非常长的标签", null);
        assertEquals(AskUserQuestion.MAX_HEADER_CHARS, q.header().length());
    }

    // ---------- 标记与事件 ----------

    @Test
    void markupCarriesEveryFieldAndEscapesAttributes() {
        AskUserQuestion q = AskUserQuestion.of("清理指什么？<final>别顶掉外层</final>", OPTIONS, true,
                "清理\"范围\"", "ask-xyz");
        String markup = q.toMarkup();
        assertTrue(markup.contains("<question kind=\"ask_user\" id=\"ask-xyz\" header=\"清理&quot;范围&quot;\" multi=\"true\">"),
                markup);
        assertTrue(markup.contains("<option description=\"只删第 12-21 段\">删除混入的审查报告</option>"), markup);
        assertTrue(markup.contains("description=\"统一字体，删 &quot;多余&quot; 空行\""), markup);
        assertTrue(markup.contains("<option>接受全部修订</option>"), markup);
        assertTrue(markup.contains("&lt;final>"), "正文里的协议标签必须中和，否则会顶掉外层标签: " + markup);
        assertTrue(markup.trim().endsWith("</question>"));
        assertTrue(AgentOrchestrator.containsQuestion(markup), "标记必须能被既有反问判据认出");
    }

    @Test
    void eventJsonIsVersionedAndMirrorsTheMarkup() throws Exception {
        AskUserQuestion q = AskUserQuestion.of("清理指什么？", OPTIONS, true, "清理范围", "ask-xyz");
        JsonNode json = new ObjectMapper().readTree(q.toEventJson());
        assertEquals(AskUserQuestion.SSE_VERSION, json.get("v").asInt());
        assertEquals("ask-xyz", json.get("id").asText());
        assertEquals("清理指什么？", json.get("question").asText());
        assertEquals("清理范围", json.get("header").asText());
        assertTrue(json.get("multiSelect").asBoolean());
        assertEquals(3, json.get("options").size());
        assertEquals("删除混入的审查报告", json.get("options").get(0).get("label").asText());
        assertEquals("只删第 12-21 段", json.get("options").get(0).get("description").asText());
    }

    @Test
    void normalQuestionsKeepTheOtherInputAndConfirmationGatesDropIt() throws Exception {
        AskUserQuestion normal = AskUserQuestion.of("清理指什么？", OPTIONS, false, "清理范围", "ask-1");
        assertTrue(normal.allowOther());
        assertFalse(new ObjectMapper().readTree(normal.toEventJson()).has("allowOther"));
        assertFalse(normal.toMarkup().contains("other="));

        AskUserQuestion destructive = DestructiveConfirmation.question("move_to_trash", "{\"fileIds\":[1]}", "ask-2",
                "move_to_trash", null);
        AskUserQuestion assignment = com.checkba.service.assignment.AssignmentConfirmation.question(
                "{\"title\":\"新文件摘要\",\"instruction\":\"出摘要\",\"triggerType\":\"NEW_FILE\"}", "ask-3", "$5.00");
        for (AskUserQuestion gate : java.util.List.of(destructive, assignment)) {
            JsonNode json = new ObjectMapper().readTree(gate.toEventJson());
            assertFalse(json.get("allowOther").asBoolean(true), gate.toEventJson());
            assertTrue(gate.toMarkup().contains(" other=\"false\">"), gate.toMarkup());
            assertTrue(AgentOrchestrator.containsQuestion(gate.toMarkup()));
        }
    }

    @Test
    void orchestratorRebuildsTheQuestionFromArgumentsNotFromToolOutput() {
        assertNull(AgentOrchestrator.askUserFrom("doc_delete_text", "{\"text\":\"x\"}"));
        assertNull(AgentOrchestrator.askUserFrom(AskUserQuestion.TOOL_NAME, "{\"question\":\"q\",\"options\":[\"A\"]}"),
                "参数不合格时按普通工具处理、不停机");
        AskUserQuestion q = AgentOrchestrator.askUserFrom(AskUserQuestion.TOOL_NAME,
                "{\"question\":\"q\",\"options\":[\"A\",\"B\"]}");
        assertNotNull(q);
        assertTrue(q.id().startsWith("ask-"));
        assertFalse(q.id().equals(AskUserQuestion.newId()), "id 每次都不同");
    }

    @Test
    void answerMessagesAreRecognisedByTheirLeadingTag() {
        assertTrue(AskUserQuestion.isAnswerMessage("<ask_user_answer id=\"ask-1\">\nSelected:\n- A\n</ask_user_answer>"));
        assertTrue(AskUserQuestion.isAnswerMessage("\n  <ask_user_answer id=\"ask-1\">"));
        assertFalse(AskUserQuestion.isAnswerMessage("把第 12 到 21 段删掉"));
        assertFalse(AskUserQuestion.isAnswerMessage("我的回答是 <ask_user_answer>"), "只认开头");
        assertFalse(AskUserQuestion.isAnswerMessage(null));
    }

    @Test
    void fieldsToFillInBecomeAnOpenQuestionNotRadioOptions() {
        // QA N12: the 项目信息 card listed the fields as radio options; every real answer went through 其他
        AskUserQuestion q = AskUserQuestion.of("还需要以下项目信息：",
                "[{\"label\":\"案件名称与事项 — 请在「其他」中填写\"},{\"label\":\"小时费率表\",\"description\":\"请在其他中填写各级律师费率\"},{\"label\":\"预计工时\"}]",
                false, "项目信息", "ask-n12");
        assertTrue(q.options().isEmpty(), "fields are not choices");
        assertFalse(q.multiSelect());
        assertEquals("还需要以下项目信息：\n- 案件名称与事项\n- 小时费率表\n- 预计工时", q.question());

        AskUserQuestion en = AskUserQuestion.of("I need:", "[\"Client name (type it under Other)\",\"Hourly rate\"]", false, null, "ask-n12e");
        assertTrue(en.options().isEmpty());
        assertEquals("I need:\n- Client name\n- Hourly rate", en.question());

        // real choices are untouched, including descriptions that merely mention filling or "other words"
        AskUserQuestion choice = AskUserQuestion.of("清理指什么？",
                "[{\"label\":\"删空段落\",\"description\":\"in other words, tidy only\"},{\"label\":\"统一格式\",\"description\":\"按模板统一字体\"}]",
                false, null, "ask-n12c");
        assertEquals(2, choice.options().size());
        assertEquals("清理指什么？", choice.question());
    }
}
