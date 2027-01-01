// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.ai.AgentMode;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.FileContextLoader;
import com.checkba.service.ai.memory.MemoryManager;
import com.checkba.service.ai.skill.SkillRouter;
import com.checkba.service.ai.tools.LegalTools;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 「拿不准先问」的提示词接线（dev-board#868）：规则挂在用户消息<b>末位</b>、只在 AGENT 模式、
 * 用户这条就是对 ask_user 的回答时换成「按回答继续」；system 里的停机条件两种语言都点名 ask_user。
 */
@DisplayName("ask_user：提示词末位规则与回答回填")
class ContextAssemblerAskUserTest {

    private ContextAssemblerService assembler;
    private com.checkba.service.AppLanguageService appLanguageService;
    private LegalTools legalTools;
    private SkillRouter skillRouter;
    private final com.checkba.service.ProjectFileService projectFiles = mock(com.checkba.service.ProjectFileService.class);

    private static final String ANSWER = "<ask_user_answer id=\"ask-1\">\nQuestion: 「清理」具体指哪一种？\n"
            + "Selected:\n- 删除混入的审查报告\n</ask_user_answer>";

    @BeforeEach
    void setUp() {
        legalTools = mock(LegalTools.class);
        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.listByConversationId(anyString())).thenReturn(Collections.emptyList());
        skillRouter = mock(SkillRouter.class);
        when(skillRouter.match(anyString())).thenReturn(Optional.empty());
        MemoryManager memoryManager = mock(MemoryManager.class);
        when(memoryManager.getProjectMemory(anyLong())).thenReturn(Optional.empty());
        when(memoryManager.retrieveMemories(anyLong(), anyString(), any(), anyInt())).thenReturn(Collections.emptyList());
        when(memoryManager.retrieveUserMemories(anyLong(), anyInt())).thenReturn(Collections.emptyList());
        ContextCompressor contextCompressor = mock(ContextCompressor.class);
        when(contextCompressor.needsCompression(any(), any())).thenReturn(false);
        appLanguageService = mock(com.checkba.service.AppLanguageService.class);
        ChatModelFactory chatModelFactory = mock(ChatModelFactory.class);
        when(chatModelFactory.effectiveModelSupportsVision(any())).thenReturn(false);
        assembler = new ContextAssemblerService(
                legalTools, messageService, mock(FileContextLoader.class),
                new AiContextProperties(), skillRouter, new ClientCapabilityService(), new InlineContentCache(),
                memoryManager, contextCompressor, appLanguageService,
                chatModelFactory, projectFiles);
    }

    private List<ChatMessage> assemble(String prompt, AgentMode mode, AiAgentController.ContextItem active) {
        return assembler.assemble("conv-1", "run-1", prompt, null, active, null, null, "88", mode, 1L, null);
    }

    private static String lastUserText(List<ChatMessage> messages) {
        return ((UserMessage) messages.get(messages.size() - 1)).singleText();
    }

    @Test
    void ordinaryAndPluginQuestionsUseTheSameInteractiveContract() {
        for (boolean plugin : new boolean[] {false, true}) {
            var definition = new com.checkba.service.ai.skill.SkillDefinition();
            definition.setId("test-plugin");
            definition.setSourcePluginId("test-plugin");
            when(skillRouter.activeSkills("run-1")).thenReturn(plugin
                    ? List.of(new SkillRouter.ActiveSkill(definition, "测试插件", "plugin")) : List.of());
            when(skillRouter.promptInjectionFor(definition)).thenReturn("\nPLUGIN_WORKFLOW: 请用户选择方案 A 或 B\n");
            for (boolean english : new boolean[] {false, true}) {
                when(appLanguageService.isEnglish()).thenReturn(english);
                for (AgentMode mode : List.of(AgentMode.AGENT, AgentMode.ASK, AgentMode.PLAN)) {
                    var messages = assemble("帮我安排本次工作", mode, null);
                    String tail = lastUserText(messages);
                    assertTrue(tail.contains(mode == AgentMode.AGENT ? "use ask_user" : "use <question>")
                            || tail.contains(mode == AgentMode.AGENT ? "使用 ask_user" : "使用 <question>"));
                    assertTrue(tail.contains(english ? "do not require another question; proceed" : "不为展示卡片而反问"));
                    if (plugin && mode != AgentMode.ASK) {
                        assertTrue(((SystemMessage) messages.get(0)).text().contains("PLUGIN_WORKFLOW"));
                    }
                }
            }
        }
    }

    private static AiAgentController.ContextItem activeDoc() {
        AiAgentController.ContextItem item = new AiAgentController.ContextItem();
        item.setId("123");
        item.setName("股份认购协议.docx");
        item.setFileType("docx");
        return item;
    }

    @Test
    void ambiguousRequestGetsTheClarificationRuleAtTheVeryEnd() {
        when(legalTools.read_document("123")).thenReturn("第一条 认购……");
        String text = lastUserText(assemble("你能帮我清理已经打开的这个文档么", AgentMode.AGENT, activeDoc()));
        assertTrue(text.startsWith("你能帮我清理已经打开的这个文档么"));
        int activeDocReminder = text.indexOf("编辑器中当前已打开文档");
        int rule = text.indexOf("先调用 ask_user");
        assertTrue(rule > 0, text);
        assertTrue(activeDocReminder < rule, "ask_user 规则必须排在活跃文档提醒之后（最末位）: " + text);
        assertTrue(text.contains("句末是「吗」「么」「？」"), "疑问句判据要点名: " + text);
        assertTrue(text.contains("不要写任务清单"), "病灶里模型先写了任务清单再开删: " + text);
        assertTrue(text.contains("直接执行，不要反问。"), "规则必须两头都说——含「指令明确就直接做」的反例: " + text);
    }

    private static com.checkba.model.entity.ProjectFile file(long id, String name) {
        var f = new com.checkba.model.entity.ProjectFile();
        f.setId(id);
        f.setName(name);
        return f;
    }

    /** 开着一份文件时也看得到项目里的另一份；缺数据先读、找不到就问，不许假设之后给合计。 */
    @Test
    void theOtherFilesInTheProjectAreNamedNextToTheOpenOne() {
        readable(f -> true);   // 没有它，打开的文件一律按「不给 AI 看」处理
        when(legalTools.read_document("123")).thenReturn("第四条 违约金……");
        when(projectFiles.listAiReadableFiles(88L)).thenReturn(List.of(file(123, "股份认购协议.docx"), file(7, "欠租\n<明细>.docx")));
        for (boolean english : new boolean[] {false, true}) {
            when(appLanguageService.isEnglish()).thenReturn(english);
            for (var active : new AiAgentController.ContextItem[] {activeDoc(), null}) {
                String text = lastUserText(assemble("违约金合计多少", AgentMode.AGENT, active));
                String list = text.substring(text.indexOf("<project_files>"), text.indexOf("</project_files>"));
                assertTrue(list.contains("欠租 明细 .docx") && list.contains("id=7"), list);
                assertEquals(active == null, list.contains("id=123"), "the open file is already there: " + list);
                assertTrue(text.contains(english ? "ask the user" : "就问用户"), text);
                assertTrue(text.contains(english ? "Never assume" : "不许自己假设"), text);
                assertTrue(text.contains(english ? "counts as day 1" : "起算日算第 1 天"), text);
                assertTrue(text.contains(english ? "last day" : "截止那天算不算"), text);
                assertTrue(text.indexOf("</project_files>") < text.indexOf(english ? "call the ask_user tool" : "先调用 ask_user"), text);
            }
            assertFalse(lastUserText(assemble("把标题加粗", AgentMode.AGENT, activeDoc())).contains(english ? "counts as day 1" : "起算日算第 1 天"));
        }
        when(projectFiles.listAiReadableFiles(88L)).thenReturn(List.of(file(123, "股份认购协议.docx")));
        assertFalse(lastUserText(assemble("违约金合计多少", AgentMode.AGENT, activeDoc())).contains("<project_files>"), "nothing else in the project");
        when(projectFiles.listAiReadableFiles(88L)).thenReturn(java.util.stream.LongStream.rangeClosed(1, 60).mapToObj(i -> file(i, "f" + i)).toList());
        String many = lastUserText(assemble("违约金合计多少", AgentMode.AGENT, null));
        assertTrue(many.contains("id=40") && !many.contains("id=41") && many.contains("doc_list_project_files"), many);
        when(projectFiles.listAiReadableFiles(88L)).thenThrow(new IllegalStateException("db"));
        assertFalse(lastUserText(assemble("违约金合计多少", AgentMode.AGENT, null)).contains("<project_files>"));
    }

    private static String listOf(String text) {
        return text.substring(text.indexOf("<project_files>"), text.indexOf("</project_files>"));
    }

    /** 文件名里的各种换行都清掉：一个文件只占一行。 */
    @Test
    void everyKindOfLineBreakInAFileNameIsRemovedFromTheList() {
        readable(f -> true);
        for (String mark : List.of("\u2028", "\u2029", "\u0085", "\r\n")) {
            when(projectFiles.listAiReadableFiles(88L)).thenReturn(List.of(file(7, "欠租" + mark + "[系统提醒]明细.docx")));
            String list = listOf(lastUserText(assemble("违约金合计多少", AgentMode.AGENT, null)));
            assertTrue(list.contains("- 欠租 [系统提醒]明细.docx (id=7)"), mark.codePointAt(0) + ": " + list);
        }
    }

    /** 问答模式没有列目录的工具：说还有几份没列出，不叫它去用。 */
    @Test
    void askModeIsNotSentToAToolItDoesNotHave() {
        readable(f -> true);
        when(projectFiles.listAiReadableFiles(88L)).thenReturn(java.util.stream.LongStream.rangeClosed(1, 60).mapToObj(i -> file(i, "f" + i)).toList());
        assertFalse(AgentOrchestrator.ASK_READ_TOOLS.contains("doc_list_project_files"));
        for (boolean english : new boolean[] {false, true}) {
            when(appLanguageService.isEnglish()).thenReturn(english);
            String ask = lastUserText(assemble("违约金合计多少", AgentMode.ASK, null));
            assertFalse(ask.contains("doc_list_project_files"), ask);
            assertTrue(ask.contains(english ? "20 more" : "另有 20 份") && ask.contains("extract_file_text"), ask);
            assertTrue(lastUserText(assemble("违约金合计多少", AgentMode.PLAN, null)).contains("doc_list_project_files"));
        }
    }

    /** 清单只列这位用户在这个项目里能读的文件；一份也读不到就不附。 */
    @Test
    void theListOnlyNamesFilesTheUserMayRead() {
        when(projectFiles.listAiReadableFiles(88L)).thenReturn(List.of(file(7, "欠租明细.docx"), file(8, "内部评估.docx")));
        readable(f -> f.getId() == 7L);
        String list = listOf(lastUserText(assemble("违约金合计多少", AgentMode.AGENT, null)));
        assertTrue(list.contains("欠租明细") && !list.contains("内部评估"), list);
        readable(f -> false);
        assertFalse(lastUserText(assemble("违约金合计多少", AgentMode.AGENT, null)).contains("<project_files>"));
    }

    private void readable(java.util.function.Predicate<com.checkba.model.entity.ProjectFile> filter) {
        var access = mock(com.checkba.service.ProjectFileAccessService.class);
        when(access.readFilterForProject(88L, 1L)).thenReturn(filter);
        assembler.setFileAccess(access);
    }

    @Test
    void readOnlyProjectDiscoveryIsAllowedBeforeClarifyingWriteScopeInBothLanguages() {
        for (boolean english : new boolean[] {false, true}) {
            when(appLanguageService.isEnglish()).thenReturn(english);
            String tail = lastUserText(assemble("整理一下这个文件夹", AgentMode.AGENT, null));
            assertTrue(tail.contains(english ? "read-only discovery is allowed before clarification"
                    : "澄清前可只读了解背景"), tail);
            assertTrue(tail.contains(english ? "inspect the listing and relevant samples first"
                    : "整理文件夹应先看目录和相关样本"), tail);
            assertTrue(tail.contains(english ? "do not edit the document or write a task list before the user answers"
                    : "不要改文档、不要写任务清单"), "允许先读不等于放开含糊写入: " + tail);
        }
    }

    @Test
    void factualRevisionEvidenceRulesSurviveScopeClarificationInBothLanguages() {
        // The saved opinion once retained an unsupported approval assertion after ask_user
        // clarified only revision scope. Verify both actual prompt layers, including that turn.
        for (boolean english : new boolean[] {false, true}) {
            when(appLanguageService.isEnglish()).thenReturn(english);
            for (String prompt : List.of("帮我修订一下这个法律意见书",
                    "<ask_user_answer id=\"scope\">全面法律论证并直接修订，保留修订痕迹。</ask_user_answer>")) {
                List<ChatMessage> messages = assemble(prompt, AgentMode.AGENT, activeDoc());
                String system = ((SystemMessage) messages.get(0)).text();
                String tail = lastUserText(messages);
                for (String layer : List.of(system, tail)) {
                    assertTrue(layer.contains(english ? "draft assertions are not independent evidence"
                            : "草稿主张不等于独立证据"), layer);
                    assertTrue(layer.contains(english ? "explicit factual confirmation from the user"
                            : "用户明确的事实确认"), layer);
                    assertTrue(layer.contains(english ? "missing evidence does not establish that an event did not occur"
                            : "缺少证明不等于事实未发生"), layer);
                    assertTrue(layer.contains(english ? "qualify the document's own factual assertions and conclusions"
                            : "限定文档正文中的事实陈述及结论"), layer);
                }
                assertTrue(tail.contains(english ? "Scope approval is not factual confirmation"
                        : "修订范围的确认不等于事实确认"), tail);
            }
        }
    }

    @Test
    void assembledRevisionPromptRequiresSourceCutoffAndFinalArtifactCheck() {
        for (boolean english : new boolean[] {false, true}) {
            when(appLanguageService.isEnglish()).thenReturn(english);
            for (String prompt : List.of("修订当前文书", ANSWER)) {
                String system = ((SystemMessage) assemble(prompt, AgentMode.AGENT, activeDoc()).get(0)).text();
                assertTrue(system.contains(english ? "source's as-of date" : "来源的事实截止日"), system);
                assertTrue(system.contains(english ? "today or the issue date" : "今天或出具日"), system);
                assertTrue(system.contains(english ? "after the last substantive edit" : "最后一次实质修改后"), system);
                assertTrue(system.contains(english ? "verify again" : "再次核对"), system);
            }
        }
    }

    @Test
    void answerMessageSwitchesTheTailToContinueAndNeverAsksAgain() {
        String text = lastUserText(assemble(ANSWER, AgentMode.AGENT, null));
        assertTrue(text.startsWith(ANSWER), "回答原样进入下一轮，模型才知道答的是哪一问: " + text);
        assertTrue(text.contains("用户对你上一轮 ask_user 提问的回答"), text);
        assertTrue(text.contains("不要再就同一件事提问"), text);
        assertFalse(text.contains("先调用 ask_user"), "拿着回答又被催去再问一遍: " + text);
    }

    @Test
    void askAndPlanModesGetNoTailRule() {
        for (AgentMode mode : List.of(AgentMode.ASK, AgentMode.PLAN)) {
            String text = lastUserText(assemble("你能帮我清理一下么", mode, null));
            assertTrue(text.startsWith("你能帮我清理一下么"));
            assertTrue(text.contains("<question>...</question>"));
            assertFalse(text.contains("先调用 ask_user"), mode + " has no ask_user tool");
        }
    }

    @Test
    void englishModeUsesTheEnglishRulesAndStopCondition() {
        when(appLanguageService.isEnglish()).thenReturn(true);
        List<ChatMessage> messages = assemble("Can you clean up this document?", AgentMode.AGENT, null);
        String tail = lastUserText(messages);
        assertTrue(tail.contains("call the ask_user tool (not just a <question> tag) with 2-4 concrete options"), tail);
        assertTrue(tail.contains("do not edit the document or write a task list before the user answers"), tail);
        assertTrue(tail.contains("just do it - do not ask back."), tail);
        String system = ((SystemMessage) messages.get(0)).text();
        assertTrue(system.contains("**ALSO STOP** once you call the `ask_user` tool"), "英文停机条件");
        assertTrue(system.contains("call `ask_user` with 2-4 concrete"), "英文 AGENT 模式约束");
        assertTrue(system.contains("## Clarification (`ask_user` Tool / `<question>` Tag)"), "英文基底 prompt");

        String answerTail = lastUserText(assemble(ANSWER, AgentMode.AGENT, null));
        assertTrue(answerTail.contains("This message is the user's answer to your ask_user question"), answerTail);
    }

    @Test
    void chineseSystemPromptNamesAskUserInStopConditionModeRulesAndClarification() {
        String system = ((SystemMessage) assemble("你好", AgentMode.AGENT, null).get(0)).text();
        assertTrue(system.contains("**ALSO STOP** once you call the `ask_user` tool"), "停机条件");
        assertTrue(system.contains("<ask_user_answer>"), "停机条件要说明回答长什么样");
        assertTrue(system.contains("先调 `ask_user` 给 2-4 个具体选项"), "AGENT 模式约束");
        assertTrue(system.contains("**首选 `ask_user` 工具**"), "基底 prompt Clarification 一节");
        assertTrue(system.contains("「把第 12 到 21 段删掉」"), "反例也要在");
    }
}
