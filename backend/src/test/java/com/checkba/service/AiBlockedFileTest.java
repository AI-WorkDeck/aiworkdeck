// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** dev-board#2801: one place decides whether the AI may read a file, and only a lawyer can change the mark. */
class AiBlockedFileTest {
    private final ProjectMemberService members = mock(ProjectMemberService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ProjectFileRepository files = mock(ProjectFileRepository.class);
    private final ProjectFileAccessService access = new ProjectFileAccessService(members, users, files);
    private ProjectFile original;

    static ProjectFile file(long id, String name) {
        ProjectFile f = new ProjectFile();
        f.setId(id); f.setProjectId(10L); f.setUserId(2L); f.setIsFolder(false);
        f.setName(name); f.setFilePath("projects/10/" + name);
        return f;
    }

    @BeforeEach void setup() {
        original = file(1L, "虚构合同.docx");
        when(members.hasReadPermission(10L, 7L)).thenReturn(true);
        when(members.hasWritePermission(10L, 7L)).thenReturn(true);
        when(files.save(any())).thenAnswer(i -> i.getArgument(0));
        role("USER");
    }

    private void role(String role) {
        User user = new User(); user.setId(7L); user.setRole(role);
        when(users.findById(7L)).thenReturn(Optional.of(user));
    }

    @Test void anOrdinaryFileIsReadableAndSoIsARowWrittenBeforeTheMarkExisted() {
        assertNull(original.getAiBlocked());
        assertTrue(ProjectFileAccessService.canAiRead(original));
        original.setAiBlocked(false);
        assertTrue(ProjectFileAccessService.canAiRead(original));
    }

    @Test void markedFilesMappingsAndRecoveryMaterialAreNotReadable() {
        assertFalse(ProjectFileAccessService.canAiRead(null));
        original.setAiBlocked(true);
        assertFalse(ProjectFileAccessService.canAiRead(original));
        ProjectFile mapping = file(2L, "renamed.txt"); mapping.setSensitiveMapping(true);
        assertFalse(ProjectFileAccessService.canAiRead(mapping));
        assertFalse(ProjectFileAccessService.canAiRead(file(3L, "a.docx.AWD-RECOVERY")));
        ProjectFile byPath = file(4L, "a.docx"); byPath.setFilePath("projects/10/a.docx.awd-recovery");
        assertFalse(ProjectFileAccessService.canAiRead(byPath));
    }

    @Test void lawyerWithWriteAccessCanMarkAndUndo() {
        assertTrue(access.setAiBlocked(original, 7L, true, null).getAiBlocked());
        var marked = original.getAiBlockedAt();
        assertNotNull(marked);
        access.setAiBlocked(original, 7L, true, null);
        assertEquals(marked, original.getAiBlockedAt(), "pressing it twice does not move the time");
        assertFalse(access.setAiBlocked(original, 7L, false, null).getAiBlocked());
        assertTrue(ProjectFileAccessService.canAiRead(original));
    }

    @Test void clientsAndReadOnlyMembersAreRefusedByTheServer() {
        when(members.isClient(10L, 7L)).thenReturn(true);
        original.setClientVisible(true);
        assertThrows(ProjectFileAccessService.FileAccessDeniedException.class, () -> access.setAiBlocked(original, 7L, false, null));
        when(members.isClient(10L, 7L)).thenReturn(false);
        when(members.hasWritePermission(10L, 7L)).thenReturn(false);
        assertThrows(ProjectFileAccessService.FileAccessDeniedException.class, () -> access.setAiBlocked(original, 7L, true, null));
        role("CLIENT");
        when(members.hasWritePermission(10L, 7L)).thenReturn(true);
        assertThrows(ProjectFileAccessService.FileAccessDeniedException.class, () -> access.setAiBlocked(original, 7L, true, null));
        verify(files, never()).save(any());
    }

    @Test void foldersAndRecoveryMaterialCannotBeSwitched() {
        ProjectFile folder = file(5L, "folder"); folder.setIsFolder(true);
        assertThrows(IllegalArgumentException.class, () -> access.setAiBlocked(folder, 7L, true, null));
        ProjectFile kit = file(6L, "a.docx.awd-recovery");
        assertThrows(IllegalArgumentException.class, () -> access.setAiBlocked(kit, 7L, false, null));
        verify(files, never()).save(any());
    }

    @Test void theRefusalNamesTheRedactedCopyButNeverTheOriginal() {
        ProjectFile copy = file(8L, "虚构合同_已脱敏.docx");
        when(files.findById(8L)).thenReturn(Optional.of(copy));
        access.setAiBlocked(original, 7L, true, 8L);
        original.setName("甲方全名.docx");
        String refusal = access.aiRefusal(original);
        assertTrue(refusal.startsWith("这份文件已设为不给 AI 看，请用脱敏后的那份，或在文件上改回来。"), refusal);
        assertTrue(refusal.contains("虚构合同_已脱敏.docx") && refusal.contains("8"), refusal);
        assertFalse(refusal.contains("甲方全名"), refusal);
        assertNull(access.aiRefusal(copy));
        copy.setIsDeleted(true);
        assertFalse(access.aiRefusal(original).contains("已脱敏"));
        copy.setIsDeleted(false); copy.setAiBlocked(true);
        assertFalse(access.aiRefusal(original).contains("已脱敏"));
    }

    @Test void theRedactedCopyMustBeAnotherReadableFileOfTheSameProject() {
        ProjectFile elsewhere = file(9L, "x.docx"); elsewhere.setProjectId(11L);
        when(files.findById(9L)).thenReturn(Optional.of(elsewhere));
        assertThrows(IllegalArgumentException.class, () -> access.setAiBlocked(original, 7L, true, 9L));
        assertThrows(IllegalArgumentException.class, () -> access.setAiBlocked(original, 7L, true, 1L));
        assertThrows(IllegalArgumentException.class, () -> access.setAiBlocked(original, 7L, true, 404L));
        assertNull(original.getAiBlocked());
    }

    @Test void blockedPathsCoverTheRecycleBinToo() {
        original.setAiBlocked(true); original.setIsDeleted(true);
        ProjectFile restored = file(2L, "b.docx"); restored.setAiBlocked(true);
        when(files.findAiBlockedCandidates(10L)).thenReturn(List.of(original, restored));
        assertEquals(Set.of("projects/10/虚构合同.docx", "projects/10/b.docx"), access.aiBlockedPaths(10L));
    }

    @Test void aDerivedFileTakesTheMarkOfAnySource() {
        original.setAiBlocked(true); original.setAiRedactedFileId(8L);
        ProjectFile plain = file(2L, "b.docx"), merged = file(3L, "merged.pdf"), clean = file(4L, "clean.docx");
        ProjectFileAccessService.inheritAiBlock(merged, plain, original);
        assertTrue(merged.getAiBlocked());
        assertEquals(8L, merged.getAiRedactedFileId());
        ProjectFileAccessService.inheritAiBlock(clean, plain);
        assertNull(clean.getAiBlocked());
    }

    @Test void requestBodiesCannotSetTheMark() throws Exception {
        ProjectFile parsed = new ObjectMapper().findAndRegisterModules()
                .readValue("{\"aiBlocked\":true,\"aiRedactedFileId\":5}", ProjectFile.class);
        assertNull(parsed.getAiBlocked());
        assertNull(parsed.getAiRedactedFileId());
        original.setAiBlocked(true);
        assertTrue(new ObjectMapper().findAndRegisterModules().writeValueAsString(original).contains("\"aiBlocked\":true"));
    }

    @Test void withoutARecordOrWithoutTheCheckTheAiGetsNothing() {
        when(files.findById(1L)).thenReturn(Optional.of(original));
        assertNull(access.aiRefusal(1L));
        assertNull(access.aiRefusal((Long) null), "no file is open");
        String unknown = access.aiRefusal(99L);
        assertEquals(ProjectFileAccessService.noRecordNotice(), unknown);
        assertEquals(unknown, ProjectFileAccessService.aiRefusal(access, 99L));
        assertEquals(unknown, ProjectFileAccessService.aiRefusal(null, 1L));
        assertNull(ProjectFileAccessService.aiRefusal((ProjectFileAccessService) null, (Long) null));
    }

    @Test void aTranscriptOutlivesItsDeletedRecording() {
        when(files.findById(1L)).thenReturn(Optional.of(original));
        assertNull(ProjectFileAccessService.aiRefusalOfTranscript(access, 1L));
        assertNull(ProjectFileAccessService.aiRefusalOfTranscript(access, 99L), "the recording was deleted for good");
        assertNotNull(ProjectFileAccessService.aiRefusalOfTranscript(null, 1L));
        original.setAiBlocked(true);
        assertNotNull(ProjectFileAccessService.aiRefusalOfTranscript(access, 1L));
        // the bean is a proxy, whose own fields are empty
        var proxies = new org.springframework.aop.framework.ProxyFactory(access);
        proxies.setProxyTargetClass(true);
        assertNotNull(ProjectFileAccessService.aiRefusalOfTranscript((ProjectFileAccessService) proxies.getProxy(), 1L));
    }
}
