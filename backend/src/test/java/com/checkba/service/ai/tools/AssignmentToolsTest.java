// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.assignment.AssignmentConfirmation;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.assignment.AssignmentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AssignmentToolsTest {

    AssignmentService service;
    ProjectAiMessageService messages;
    SseEmitterService sse;
    AssignmentTools tools;

    @BeforeEach
    void setUp() {
        LangText.reset();
        service = mock(AssignmentService.class);
        messages = mock(ProjectAiMessageService.class);
        sse = mock(SseEmitterService.class);
        tools = new AssignmentTools(service, messages, sse, true);
        when(service.canUse(anyLong(), anyLong())).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
    }

    @Test
    void refusedInsideAnAssignmentRun() {
        when(messages.conversationScopeOf("conv-a")).thenReturn("assignment");
        String out = tools.create_assignment("t", "i", "NEW_FILE", null, null, null, null, null, null, null, null, null, 7L, "conv-a", 3L);
        assertTrue(out.startsWith("Error:"), out);
        verify(service, never()).create(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(sse);
    }

    @Test
    void aCallThatDidNotPassTheConfirmationCardCreatesNothing() {
        String out = tools.create_assignment("新文件摘要", "先出摘要和风险清单", "NEW_FILE", null, null, null, null, null, null, null, null, null, 7L, "conv-1", 3L);
        assertTrue(out.startsWith("Error:") && out.contains("确认卡"), out);
        verify(service, never()).create(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(sse);
    }

    @Test
    void theApprovedJsonIsWhatRunsNotTheBoundParameters() {
        AssistantAssignment a = new AssistantAssignment();
        a.setTitle("周报");
        a.setTriggerType(AssistantAssignment.SCHEDULE);
        a.setFrequency(AssistantAssignment.WEEKLY);
        a.setDayOfWeek(1);
        a.setTimeOfDay("09:00");
        when(service.create(any(), eq(7L), eq(3L), eq("conv-2"), any(), any())).thenReturn(a);
        AssignmentConfirmation.approve("conv-2", "{\"title\":\"周报\",\"instruction\":\"出本案进展\","
                + "\"triggerType\":\"SCHEDULE\",\"frequency\":\"WEEKLY\",\"dayOfWeek\":1,\"timeOfDay\":\"09:00\"}");
        // the bound parameters disagree (as Integer.parseInt("+3") would); the approved JSON wins
        tools.create_assignment("别的", "别的", "SCHEDULE", "WEEKLY", 3, "10:00", null, null, null, null, null, null, 7L, "conv-2", 3L);
        org.mockito.ArgumentCaptor<com.checkba.service.assignment.AssignmentDraft> d =
                org.mockito.ArgumentCaptor.forClass(com.checkba.service.assignment.AssignmentDraft.class);
        verify(service).create(d.capture(), eq(7L), eq(3L), eq("conv-2"), any(), any());
        assertEquals(1, d.getValue().dayOfWeek());
        assertEquals("出本案进展", d.getValue().instruction());
    }

    @Test
    void invalidArgumentsCreateNothing() {
        AssignmentConfirmation.approve("conv-1", "{\"title\":\"t\",\"instruction\":\"i\",\"triggerType\":\"DATE\"}");
        String out = tools.create_assignment("t", "i", "DATE", null, null, null, null, null, null, null, null, null, 7L, "conv-1", 3L);
        assertTrue(out.startsWith("Error:") && out.contains("没有建立"), out);
        verify(service, never()).create(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(sse);
    }

    @Test
    void createsAndTellsTheOpenListToRefresh() {
        AssistantAssignment a = new AssistantAssignment();
        a.setId(12L);
        a.setTitle("新文件摘要");
        a.setInstruction("先出摘要和风险清单");
        a.setTriggerType(AssistantAssignment.NEW_FILE);
        when(service.create(any(), eq(7L), eq(3L), eq("conv-1"), any(), any())).thenReturn(a);

        AssignmentConfirmation.approve("conv-1", "{\"title\":\"新文件摘要\",\"instruction\":\"先出摘要和风险清单\",\"triggerType\":\"NEW_FILE\"}");
        String out = tools.create_assignment("新文件摘要", "先出摘要和风险清单", "NEW_FILE", null, null, null, null, null, null, null, null, null, 7L, "conv-1", 3L);

        assertFalse(out.startsWith("Error"), out);
        assertTrue(out.contains("交办已设好：以后每有新文件进入本项目，我先出摘要和风险清单，存成新文件，并在右上角消息中心提醒你。"
                + "可在上方的交办列表里暂停、修改或删除。"), out);
        // dev-board#2509 F：交给模型照抄的那句话里没有任何引号，没有可被改成直引号的地方
        String sentence = out.substring(out.indexOf("交办已设好"));
        assertFalse(sentence.matches("(?s).*[\"'“”‘’「」『』].*"), sentence);
        assertTrue(out.contains("一字不改") && out.contains("不要说「系统」「规则」"), out);
        verify(sse).send("conv-1", "client_action", "{\"action\":\"assignment_changed\",\"projectId\":7}");
    }

    // ---------------------------------------------------------------- where the tool is not offered (复审 5 / 17)

    private static com.checkba.model.entity.Project project(String type) {
        com.checkba.model.entity.Project p = new com.checkba.model.entity.Project();
        p.setId(7L);
        p.setProjectType(type);
        return p;
    }

    private static final String APPROVED = "{\"title\":\"新文件摘要\",\"instruction\":\"先出摘要\",\"triggerType\":\"NEW_FILE\"}";

    @Test
    void refusedInLooseFileAndScratchWorkspacesEvenAfterTheCard() {
        com.checkba.repository.ProjectRepository projects = mock(com.checkba.repository.ProjectRepository.class);
        tools.setProjects(projects);
        for (String type : new String[] {com.checkba.model.entity.Project.LOOSE_FILES, com.checkba.model.entity.Project.SCRATCH,
                com.checkba.model.entity.Project.ASSISTANT}) {
            when(projects.findById(7L)).thenReturn(java.util.Optional.of(project(type)));
            assertNotNull(tools.unavailableReason(7L, 3L, "conv-1"), type);
            AssignmentConfirmation.approve("conv-1", APPROVED);
            String out = tools.create_assignment("新文件摘要", "先出摘要", "NEW_FILE", null, null, null, null, null, null, null, null, null, 7L, "conv-1", 3L);
            assertTrue(out.startsWith("Error:") && out.contains("项目"), type + " → " + out);
            assertNull(AssignmentConfirmation.takeApproved("conv-1"), "the approved card is used up");
        }
        when(projects.findById(7L)).thenReturn(java.util.Optional.of(project("LITIGATION")));
        assertNull(tools.unavailableReason(7L, 3L, "conv-1"));
        verify(service, never()).create(any(), any(), any(), any(), any(), any());
    }

    @Test
    void refusedForAClientViewer() {
        when(service.canUse(7L, 5L)).thenReturn(false);
        AssignmentConfirmation.approve("conv-c", APPROVED);
        String out = tools.create_assignment("新文件摘要", "先出摘要", "NEW_FILE", null, null, null, null, null, null, null, null, null, 7L, "conv-c", 5L);
        assertTrue(out.startsWith("Error:"), out);
        verify(service, never()).create(any(), any(), any(), any(), any(), any());
    }

    @Test
    void refusedInOfficeAndWpsTaskPanes() {
        com.checkba.service.ai.ClientCapabilityService caps = new com.checkba.service.ai.ClientCapabilityService();
        caps.record("conv-office", "office", "word", "wps");
        tools.setCapabilities(caps);
        assertNotNull(tools.unavailableReason(7L, 3L, "conv-office"));
        assertNull(tools.unavailableReason(7L, 3L, "conv-desktop"), "the desktop workbench (LOWA, the default) keeps it");
    }

    @Test
    void theConfirmationSentenceForASchedule() {
        AssistantAssignment a = new AssistantAssignment();
        a.setTitle("本案进展");
        a.setInstruction("出一份本案进展简报。");
        a.setTriggerType(AssistantAssignment.SCHEDULE);
        a.setFrequency(AssistantAssignment.DAILY);
        a.setTimeOfDay("09:00");
        String out = AssignmentTools.confirmationReply(a);
        assertTrue(out.contains("交办已设好：每天 09:00，我出一份本案进展简报，存成新文件，并在右上角消息中心提醒你。"), out);
        assertFalse(out.replace("不要说「系统」「规则」或「机器人」", "").contains("系统"), out);
        String en = com.checkba.service.AppLanguageScope.call("en-US", () -> AssignmentTools.confirmationReply(a));
        assertTrue(en.contains("Standing instruction set: every day at 09:00, I will"), en);
    }

    @Test
    void oneDecisionForTheToolThePromptRuleAndTheGate() {
        com.checkba.repository.ProjectRepository projects = mock(com.checkba.repository.ProjectRepository.class);
        tools.setProjects(projects);
        when(service.canUse(7L, 3L)).thenReturn(true);
        when(projects.findById(7L)).thenReturn(java.util.Optional.of(project("LITIGATION")));
        assertTrue(tools.offeredIn(7L, 3L, "conv-desktop"), "a normal desktop matter chat");

        for (String type : new String[] {com.checkba.model.entity.Project.LOOSE_FILES, com.checkba.model.entity.Project.SCRATCH,
                com.checkba.model.entity.Project.ASSISTANT}) {
            when(projects.findById(7L)).thenReturn(java.util.Optional.of(project(type)));
            assertFalse(tools.offeredIn(7L, 3L, "conv-desktop"), type);
        }
        when(projects.findById(7L)).thenReturn(java.util.Optional.of(project("LITIGATION")));
        when(service.canUse(7L, 5L)).thenReturn(false);
        assertFalse(tools.offeredIn(7L, 5L, "conv-desktop"), "client view");
        AssignmentTools server = new AssignmentTools(service, messages, sse, false);
        assertFalse(server.offeredIn(7L, 3L, "conv-desktop"), "team server / cloud (not local mode)");
        when(messages.conversationScopeOf("conv-run")).thenReturn("assignment");
        assertFalse(tools.offeredIn(7L, 3L, "conv-run"), "an assignment's own run");
    }

    @Test
    void theHandedSentenceHasNoQuoteMarksInAnyLanguageEvenWhenTheInstructionHasSome() {
        com.checkba.model.entity.AssistantAssignment a = new com.checkba.model.entity.AssistantAssignment();
        a.setTriggerType(com.checkba.model.entity.AssistantAssignment.NEW_FILE);
        a.setInstruction("先出“摘要”和「风险清单」，标明'来源'");
        String zh = AssignmentTools.confirmationReply(a);
        String zhSentence = zh.substring(zh.indexOf("交办已设好"));
        assertEquals("交办已设好：以后每有新文件进入本项目，我先出摘要和风险清单，标明来源，存成新文件，并在右上角消息中心提醒你。"
                + "可在上方的交办列表里暂停、修改或删除。", zhSentence);
        String en = com.checkba.service.AppLanguageScope.call("en-US", () -> AssignmentTools.confirmationReply(a));
        String enSentence = en.substring(en.indexOf("Standing instruction set"));
        assertTrue(enSentence.contains("in the message center at the top right."), enSentence);
        assertTrue(enSentence.endsWith("You can pause, edit or delete it in the standing instructions list above."), enSentence);
        assertFalse(enSentence.matches("(?s).*[\"'“”‘’「」『』].*"), enSentence);
    }

    @Test
    void toolDescriptionForbidsInventingClientSide() throws Exception {
        var method = AssignmentTools.class.getMethod("create_assignment",
                String.class, String.class, String.class, String.class, Integer.class, String.class,
                String.class, Integer.class, String.class, Long.class, String.class,
                Long.class, Long.class, String.class, Long.class);
        dev.langchain4j.agent.tool.Tool toolAnn = method.getAnnotation(dev.langchain4j.agent.tool.Tool.class);
        assertNotNull(toolAnn);
        String desc = String.join(" ", toolAnn.value());
        assertTrue(desc.contains("不要替用户编造未说明的代理立场"), desc);
        assertTrue(desc.contains("DATE_APPROACHING") && desc.contains("PROPOSE_REVISION"), desc);
    }

    @Test
    void confirmationSentenceCoversDateApproachingAndProposeRevision() {
        AssistantAssignment dateA = new AssistantAssignment();
        dateA.setTriggerType(AssistantAssignment.DATE_APPROACHING);
        dateA.setTargetDate(java.time.LocalDate.of(2027, 1, 15));
        dateA.setLeadDays(3);
        dateA.setTargetLabel("举证期限");
        dateA.setInstruction("核查证据并准备清单");
        String zhDate = AssignmentTools.confirmationSentence(dateA);
        assertTrue(zhDate.contains("2027 年 1 月 15 日举证期限前 3 天"), zhDate);
        assertFalse(zhDate.contains("2027-01-15"), zhDate);

        AssistantAssignment revA = new AssistantAssignment();
        revA.setTriggerType(AssistantAssignment.NEW_FILE);
        revA.setOutputMode(AssistantAssignment.OUTPUT_PROPOSE_REVISION);
        revA.setInstruction("用修订模式标出违约金和管辖风险条款的修改建议");
        String zhRev = AssignmentTools.confirmationSentence(revA);
        assertTrue(zhRev.contains("以待审修订建议呈现且在经你接受前不改原文件"), zhRev);
        String enRev = com.checkba.service.AppLanguageScope.call("en-US", () -> AssignmentTools.confirmationSentence(revA));
        assertTrue(enRev.contains("propose tracked-change revisions without modifying original files until you accept"), enRev);
    }
}
