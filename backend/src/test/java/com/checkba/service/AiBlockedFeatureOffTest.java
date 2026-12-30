// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.controller.AuthController;
import com.checkba.controller.ProjectFileController;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 「不给 AI 看」 switched off (dev-board#2801): no new mark, no text that names the feature, old protection stays. */
class AiBlockedFeatureOffTest {
    private boolean before;

    @BeforeEach void off() { before = AiBlockedFeature.set(false); }

    @AfterEach void back() { AiBlockedFeature.set(before); }

    @Test void theReleaseShipsWithTheSwitchOff() throws Exception {
        try (var yml = getClass().getResourceAsStream("/application.yml")) {
            String config = new String(yml.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(config.contains("enabled: ${AWD_AI_BLOCKED_ENABLED:false}"), "files.ai-blocked.enabled must default to false");
        }
    }

    @Test void aLawyerCannotSetAMark() throws Exception {
        ProjectFileAccessService access = mock(ProjectFileAccessService.class);
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProjectFileController(mock(ProjectFileService.class), members, access, null, null, null)).build();
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            mvc.perform(put("/api/projects/10/files/1/ai-access").header("X-Session-Id", "s")
                    .contentType("application/json").content("{\"aiBlocked\":true}")).andExpect(status().isNotFound());
        }
        verify(access, never()).setAiBlocked(any(), any(), anyBoolean(), any());
    }

    @Test void recoveryMaterialIsStillRefusedWithTheOldWords() {
        ProjectFile mapping = new ProjectFile();
        mapping.setId(1L); mapping.setProjectId(10L); mapping.setName("a.docx"); mapping.setSensitiveMapping(true);
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        assertFalse(ProjectFileAccessService.canAiRead(mapping));
        assertEquals(SensitiveRecoveryKit.aiReadNotice(), ProjectFileAccessService.aiRefusal(mapping, files));
        AiBlockedFeature.set(true);
        assertEquals(ProjectFileAccessService.aiBlockedNotice(), ProjectFileAccessService.aiRefusal(mapping, files));
    }

    @Test void noTextReachableWithoutAMarkNamesTheFeature() {
        for (String text : new String[]{ProjectFileAccessService.aiBlockedNotice(), ProjectFileAccessService.aiBlockedName(),
                ProjectFileAccessService.noRecordNotice(), ProjectFileAccessService.aiRefusal((ProjectFileAccessService) null, 5L),
                ProjectFileAccessService.incomingNotice(), ProjectFileAccessService.aiRefusal(marked(false), mock(ProjectFileRepository.class))}) {
            assertFalse(text.contains("不给 AI") || text.contains("not for the AI") || text.contains("kept from the AI"), text);
        }
    }

    /** The local-AI-only folder says the file, or the version history, was not given to the current AI (coordinator decision, 2026-12-30). */
    @Test void theLocalAiOnlyFolderSaysWhatWasNotGivenToTheCurrentAi() {
        for (boolean on : new boolean[]{false, true}) {
            AiBlockedFeature.set(on);
            assertEquals("这份文件在知识库里设为“只用本机 AI”的文件夹中，没有交给当前的 AI。目前本机 AI 也只能读其中的笔记，不能读 Word、PDF 等文件。",
                    AppLanguageScope.call("zh-CN", ProjectFileAccessService::localAiPlaceNotice));
            assertEquals("This file is in a knowledge base folder set to local AI only, so it was not given to the current AI. For now, a local AI can read only the notes there, not Word, PDF or other files.",
                    AppLanguageScope.call("en-US", ProjectFileAccessService::localAiPlaceNotice));
            assertEquals("这个项目里有知识库设为“只用本机 AI”的文件夹，版本记录没有交给当前的 AI。",
                    AppLanguageScope.call("zh-CN", ProjectFileAccessService::localAiHistoryNotice));
            assertEquals("This project holds a knowledge base folder set to local AI only, so its version history was not given to the current AI.",
                    AppLanguageScope.call("en-US", ProjectFileAccessService::localAiHistoryNotice));
        }
    }

    // ---- restored (de-redacted) files keep their mark and say why (coordinator decision, 2026-12-30) ----

    static final String RESTORED_ZH = "这份文件含有还原后的真实信息，AI 没有读取。需要 AI 处理时，请用脱敏后的那一份。";
    static final String RESTORED_EN = "This file contains restored real information, so the AI did not read it. To have the AI work on it, use the redacted copy.";

    private static ProjectFile marked(boolean restored) {
        ProjectFile file = new ProjectFile();
        file.setId(3L); file.setProjectId(10L); file.setName("合同（已复敏）.docx"); file.setAiBlocked(true);
        if (restored) file.setAiBlockRestored(true);
        return file;
    }

    @Test void aRestoredFileIsRefusedWithTheRestoredWords() {
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        assertFalse(ProjectFileAccessService.canAiRead(marked(true)));
        assertEquals(RESTORED_ZH, ProjectFileAccessService.aiRefusal(marked(true), files));
        String[] en = new String[1];
        AppLanguageScope.run("en-US", () -> en[0] = ProjectFileAccessService.aiRefusal(marked(true), files));
        assertEquals(RESTORED_EN, en[0]);
        AiBlockedFeature.set(true); // switched on: the words of 0.100 as they were
        assertEquals(ProjectFileAccessService.aiBlockedNotice(), ProjectFileAccessService.aiRefusal(marked(true), files));
    }

    @Test void anyOtherMarkGetsTheNeutralWords() {
        assertEquals("这份文件无法读取。", ProjectFileAccessService.aiRefusal(marked(false), mock(ProjectFileRepository.class)));
    }

    @Test void aCopyOfARestoredFileCarriesTheRestoredWords() {
        ProjectFile copy = new ProjectFile();
        copy.setProjectId(10L); copy.setName("副本.docx");
        ProjectFileAccessService.inheritAiBlock(copy, marked(true));
        assertEquals(Boolean.TRUE, copy.getAiBlockRestored());
        assertEquals(RESTORED_ZH, ProjectFileAccessService.aiRefusal(copy, mock(ProjectFileRepository.class)));
        ProjectFile other = new ProjectFile();
        other.setProjectId(10L);
        ProjectFileAccessService.inheritAiBlock(other, marked(false));
        assertNotEquals(Boolean.TRUE, other.getAiBlockRestored());
    }

    @Test void storingARestoredMarkWritesTheFlagToo() {
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        ProjectFileAccessService.storeAiBlock(marked(true), files);
        verify(files).markAiBlockRestored(3L);
        ProjectFileAccessService.storeAiBlock(marked(false), files);
        verify(files, times(1)).markAiBlockRestored(anyLong());
    }

    @Test void theRestoreFlowStillCreatesMarkedRestoredFiles() throws Exception {
        ProjectFileService service = mock(ProjectFileService.class, CALLS_REAL_METHODS);
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "projectFileRepository", files);
        ProjectFile made = new ProjectFile(); made.setId(4L); made.setProjectId(10L);
        doReturn(made).when(service).createFile(any(), any(), any(), any(), any(), any(), any(), any());
        ProjectFile created = service.createAiBlockedFile(10L, null, "合同（已复敏）.docx", "docx", 1L, "p", "w", 7L);
        assertEquals(Boolean.TRUE, created.getAiBlocked());
        assertEquals(Boolean.TRUE, created.getAiBlockRestored());
        verify(files).markAiBlockRestored(4L);
        assertEquals(RESTORED_ZH, ProjectFileAccessService.aiRefusal(created, files));
    }
}
