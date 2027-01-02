// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.ai.AgentMode;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.AppLanguageService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.FileContextLoader;
import com.checkba.service.ai.memory.MemoryManager;
import com.checkba.service.ai.skill.SkillRouter;
import com.checkba.service.ai.tools.LegalTools;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 事项 920 跨案件并排机密防泄密后端围栏单测：
 * 普通案件对话严禁把同用户可读的其他案件文件注入 AI 上下文或 activeContext；
 * 随手工作区（SCRATCH）显式只读跨项目调取照常放行。
 */
@DisplayName("跨案件上下文隔离：普通案件拒绝他案文件，SCRATCH 显式只读调取不受影响")
class ContextAssemblerCrossMatterIsolationTest {

    private ContextAssemblerService assembler;
    private LegalTools legalTools;
    private ProjectFileService projectFiles;
    private ProjectRepository projectRepository;

    @BeforeEach
    void setUp() {
        legalTools = mock(LegalTools.class);
        projectFiles = mock(ProjectFileService.class);
        projectRepository = mock(ProjectRepository.class);

        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.listByConversationId(anyString())).thenReturn(Collections.emptyList());
        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.match(anyString())).thenReturn(Optional.empty());
        MemoryManager memoryManager = mock(MemoryManager.class);
        when(memoryManager.getProjectMemory(anyLong())).thenReturn(Optional.empty());
        when(memoryManager.retrieveMemories(anyLong(), anyString(), any(), anyInt())).thenReturn(Collections.emptyList());
        when(memoryManager.retrieveUserMemories(anyLong(), anyInt())).thenReturn(Collections.emptyList());
        ContextCompressor contextCompressor = mock(ContextCompressor.class);
        when(contextCompressor.needsCompression(any(), any())).thenReturn(false);
        AppLanguageService appLanguageService = mock(AppLanguageService.class);
        ChatModelFactory chatModelFactory = mock(ChatModelFactory.class);
        when(chatModelFactory.effectiveModelSupportsVision(any())).thenReturn(false);

        assembler = new ContextAssemblerService(
                legalTools, messageService, mock(FileContextLoader.class),
                new AiContextProperties(), skillRouter, new ClientCapabilityService(), new InlineContentCache(),
                memoryManager, contextCompressor, appLanguageService,
                chatModelFactory, projectFiles);
        assembler.setProjectRepository(projectRepository);
        com.checkba.service.ProjectFileAccessService fileAccess = mock(com.checkba.service.ProjectFileAccessService.class);
        when(fileAccess.aiRefusal(anyLong())).thenReturn(null);
        assembler.setFileAccess(fileAccess);

        Project matterA = new Project();
        matterA.setId(10L);
        matterA.setProjectType("BLANK");
        when(projectRepository.findById(10L)).thenReturn(Optional.of(matterA));

        Project scratch = new Project();
        scratch.setId(99L);
        scratch.setProjectType(Project.SCRATCH);
        when(projectRepository.findById(99L)).thenReturn(Optional.of(scratch));

        ProjectFile secretFileB = new ProjectFile();
        secretFileB.setId(205L);
        secretFileB.setProjectId(20L);
        secretFileB.setName("案件B保密备忘录.docx");
        when(projectFiles.findFile(205L)).thenReturn(Optional.of(secretFileB));

        ProjectFile ownFileA = new ProjectFile();
        ownFileA.setId(101L);
        ownFileA.setProjectId(10L);
        ownFileA.setName("案件A合同.docx");
        when(projectFiles.findFile(101L)).thenReturn(Optional.of(ownFileA));

        when(legalTools.read_document("205")).thenReturn("SECRET_MATTER_B_CONTENT_DO_NOT_LEAK");
        when(legalTools.read_document("101")).thenReturn("MATTER_A_NORMAL_CONTENT");
    }

    private String systemPrompt(List<ChatMessage> messages) {
        return messages.stream()
                .filter(SystemMessage.class::isInstance)
                .map(m -> ((SystemMessage) m).text())
                .reduce("", String::concat);
    }

    @Test
    void normalMatterRejectsCrossMatterAttachmentEvenIfReadOnlyForged() {
        AiAgentController.ContextItem crossFile = new AiAgentController.ContextItem();
        crossFile.setId("205");
        crossFile.setName("案件B保密备忘录.docx");
        crossFile.setFileType("docx");
        crossFile.setReadOnly(true);
        crossFile.setProjectName("案件B");

        AiAgentController.ContextItem ownFile = new AiAgentController.ContextItem();
        ownFile.setId("101");
        ownFile.setName("案件A合同.docx");
        ownFile.setFileType("docx");

        List<ChatMessage> msgs = assembler.assemble(
                "conv-A", "run-1", "审查附件", List.of(crossFile, ownFile), null,
                null, null, "10", AgentMode.AGENT, 7L, null);
        String sys = systemPrompt(msgs);

        verify(legalTools, never()).read_document("205");
        assertFalse(sys.contains("SECRET_MATTER_B_CONTENT_DO_NOT_LEAK"));
        assertTrue(sys.contains("该文件属于其他案件"));
        assertTrue(sys.contains("MATTER_A_NORMAL_CONTENT"));
    }

    @Test
    void normalMatterRejectsCrossMatterActiveContext() {
        AiAgentController.ContextItem crossActive = new AiAgentController.ContextItem();
        crossActive.setId("205");
        crossActive.setName("案件B保密备忘录.docx");
        crossActive.setFileType("docx");

        List<ChatMessage> msgs = assembler.assemble(
                "conv-A", "run-2", "看下当前文档", Collections.emptyList(), crossActive,
                null, null, "10", AgentMode.AGENT, 7L, null);
        String sys = systemPrompt(msgs);

        verify(legalTools, never()).read_document("205");
        assertFalse(sys.contains("SECRET_MATTER_B_CONTENT_DO_NOT_LEAK"));
        assertFalse(sys.contains("案件B保密备忘录.docx"));
    }

    @Test
    void scratchWorkspaceStillAllowsExplicitReadOnlyCrossProjectReference() {
        AiAgentController.ContextItem crossRef = new AiAgentController.ContextItem();
        crossRef.setId("205");
        crossRef.setName("案件B保密备忘录.docx");
        crossRef.setFileType("docx");
        crossRef.setReadOnly(true);
        crossRef.setProjectName("案件B");

        List<ChatMessage> msgs = assembler.assemble(
                "conv-scratch", "run-3", "参考一下", List.of(crossRef), null,
                null, null, "99", AgentMode.AGENT, 7L, null);
        String sys = systemPrompt(msgs);

        assertTrue(sys.contains("SECRET_MATTER_B_CONTENT_DO_NOT_LEAK"));
    }
}
