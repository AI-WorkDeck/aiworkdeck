// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.revision;

import com.checkba.model.entity.PendingRevision;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.PendingRevisionRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectMemberService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PendingRevisionServiceTest {

    private static final long USER = 7L;
    private PendingRevisionRepository repo;
    private ProjectFileRepository files;
    private ProjectMemberService members;
    private com.checkba.service.file.ProjectFileTextExtractor extractor;
    private PendingRevisionService service;
    private ProjectFile file;
    private final List<PendingRevision> store = new ArrayList<>();

    @BeforeEach
    void setUp() {
        repo = mock(PendingRevisionRepository.class);
        files = mock(ProjectFileRepository.class);
        members = mock(ProjectMemberService.class);
        extractor = mock(com.checkba.service.file.ProjectFileTextExtractor.class);
        service = new PendingRevisionService(repo, files, members, new ObjectMapper(), extractor);
        file = new ProjectFile();
        file.setId(3L);
        file.setProjectId(1L);
        file.setName("contract.docx");
        file.setFileType("docx");
        file.setIsFolder(false);
        file.setIsDeleted(false);
        file.setFileSize(100L);
        file.setUpdatedAt(LocalDateTime.of(2026, 11, 7, 10, 0));
        when(files.findById(3L)).thenReturn(Optional.of(file));
        when(members.hasWritePermission(1L, USER)).thenReturn(true);
        when(repo.save(any())).thenAnswer(i -> {
            PendingRevision r = i.getArgument(0);
            if (r.getId() == null) { r.setId(11L); store.add(r); }
            return r;
        });
        when(repo.findById(11L)).thenAnswer(i -> store.stream().findFirst());
        when(repo.findByProjectIdOrderByCreatedAtAsc(1L)).thenAnswer(i -> List.copyOf(store));
    }

    private PendingRevision propose() {
        return service.propose(USER, 3L, PendingRevisionService.fileVersion(file), List.of(
                new PendingRevisionService.Edit("甲方", "买方", "统一称谓"),
                new PendingRevisionService.Edit("乙方", "卖方", null)), "mcp:claude-code");
    }

    @Test
    void acceptWithMatchingBaseReturnsEditsAndKeepsRecordUntilApplied() {
        PendingRevision r = propose();
        assertEquals(1, service.listByProject(USER, 1L).size());

        Map<String, Object> out = service.accept(USER, 11L);
        List<?> edits = (List<?>) out.get("edits");
        assertEquals(2, edits.size());
        assertEquals("甲方", ((PendingRevisionService.Edit) edits.get(0)).find());
        assertEquals("PENDING", r.getStatus());
        verify(repo, never()).delete(any(PendingRevision.class));

        service.markApplied(USER, 11L);
        verify(repo).delete(r);
    }

    @Test
    void nothingIsProposedForACaseDeletedMeanwhile() {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases();
        service.setPresence(cases.presence);
        when(repo.countByFileId(3L)).thenAnswer(i -> {
            cases.delete(1L);   // after the access check, before the row is written
            return 0L;
        });
        assertThrows(PendingRevisionService.RevisionException.class, this::propose);
        verify(repo, never()).save(any());
    }

    @Test
    void baseVersionMismatchMarksStaleAndReturnsNoEdits() {
        PendingRevision r = propose();
        file.setFileSize(101L);
        assertThrows(PendingRevisionService.StaleRevisionException.class, () -> service.accept(USER, 11L));
        assertEquals("STALE", r.getStatus());
        verify(repo, never()).delete(any(PendingRevision.class));
        // 过期后再次接受仍拒绝，即使文件“恢复”到原版本
        file.setFileSize(100L);
        assertThrows(PendingRevisionService.StaleRevisionException.class, () -> service.accept(USER, 11L));
    }

    @Test
    void progressIsRecordedAndResumeSkipsBaseVersionCheck() {
        PendingRevision r = propose();
        service.recordProgress(USER, 11L, 1);
        service.recordProgress(USER, 11L, 0); // 只增不减
        assertEquals(1, r.getAppliedCount());
        file.setFileSize(555L); // 文档已被自己的第一条修订改过
        Map<String, Object> out = service.accept(USER, 11L);
        assertEquals(1, out.get("appliedCount"));
        assertEquals("PENDING", r.getStatus());
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.recordProgress(USER, 11L, 3));
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.recordProgress(99L, 11L, 1));
    }

    @Test
    void proposeRejectsBaseVersionMismatch() {
        PendingRevisionService.RevisionException e = assertThrows(PendingRevisionService.RevisionException.class,
                () -> service.propose(USER, 3L, "1-1", List.of(new PendingRevisionService.Edit("a", "b", null)), "mcp:x"));
        assertTrue(e.getMessage().contains(PendingRevisionService.fileVersion(file)));
        assertTrue(store.isEmpty());
    }

    @Test
    void listMarksStaleWhenFileChanged() {
        PendingRevision r = propose();
        file.setFileSize(999L);
        Map<String, Object> row = service.listByProject(USER, 1L).get(0);
        assertEquals("STALE", row.get("status"));
        assertEquals("STALE", r.getStatus());
    }

    @Test
    void rejectDeletes() {
        PendingRevision r = propose();
        service.reject(USER, 11L);
        verify(repo).delete(r);
    }

    @Test
    void nonMemberCannotProposeListAcceptOrReject() {
        PendingRevision r = propose();
        long outsider = 99L;
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.propose(outsider, 3L, "v",
                List.of(new PendingRevisionService.Edit("a", "b", null)), "mcp:x"));
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.listByProject(outsider, 1L));
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.accept(outsider, 11L));
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.reject(outsider, 11L));
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.markApplied(outsider, 11L));
        verify(repo, never()).delete(r);
    }

    @Test
    void validatesInputsAndWordOnly() {
        String v = PendingRevisionService.fileVersion(file);
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.propose(USER, 3L, v, List.of(), "s"));
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.propose(USER, 3L, v,
                List.of(new PendingRevisionService.Edit("", "b", null)), "s"));
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.propose(USER, 3L, v,
                List.of(new PendingRevisionService.Edit("a".repeat(PendingRevisionService.MAX_FIND_CHARS + 1), "b", null)), "s"));
        List<PendingRevisionService.Edit> many = new ArrayList<>();
        for (int i = 0; i <= PendingRevisionService.MAX_EDITS; i++) many.add(new PendingRevisionService.Edit("a" + i, "b", null));
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.propose(USER, 3L, v, many, "s"));
        file.setName("sheet.xlsx");
        assertThrows(PendingRevisionService.RevisionException.class, () -> service.propose(USER, 3L, v,
                List.of(new PendingRevisionService.Edit("a", "b", null)), "s"));
    }

    @Test
    void missingAndAmbiguousFindsAreRejectedPerEditAndNothingIsQueued() throws Exception {
        when(extractor.extract(file)).thenReturn("第一条 甲方应付款。\n第二条 甲方应验收。\n第三条 乙方交货。");
        String v = PendingRevisionService.fileVersion(file);
        PendingRevisionService.RevisionException e = assertThrows(PendingRevisionService.RevisionException.class,
                () -> service.propose(USER, 3L, v, List.of(
                        new PendingRevisionService.Edit("乙方交货", "乙方按期交货", null),
                        new PendingRevisionService.Edit("甲方", "买方", null),
                        new PendingRevisionService.Edit("丙方", "卖方", null)), "mcp:claude-code"));
        assertFalse(e.getMessage().contains("edits[0]"), e.getMessage());
        assertTrue(e.getMessage().contains("edits[1]") && e.getMessage().contains("2"), e.getMessage());
        assertTrue(e.getMessage().contains("edits[2]"), e.getMessage());
        verify(repo, never()).save(any());
    }

    @Test
    void findsAreCheckedInApplyOrderAgainstTheReadFileText() throws Exception {
        // 删除标记按接受后的最终文字核对；第二条命中的是第一条刚换进去的文字
        when(extractor.extract(file)).thenReturn("付款期限：15⟦原:7⟧日。\n甲方签字。");
        PendingRevision r = service.propose(USER, 3L, PendingRevisionService.fileVersion(file), List.of(
                new PendingRevisionService.Edit("15日", "30日", null),
                new PendingRevisionService.Edit("30日。", "30个工作日。", null)), "mcp:claude-code");
        assertEquals(11L, r.getId());
    }

    @Test
    void unreadableTextDoesNotBlockTheProposal() throws Exception {
        when(extractor.extract(file)).thenThrow(new java.io.IOException("encrypted"));
        assertEquals(11L, propose().getId());
    }

    @Test
    void noProposalForAFileKeptFromTheAi() {
        file.setAiBlocked(true);
        assertEquals(com.checkba.service.ProjectFileAccessService.aiBlockedNotice(),
                assertThrows(PendingRevisionService.RevisionException.class, this::propose).getMessage());
        assertTrue(store.isEmpty());
        file.setAiBlocked(false);
        assertNotNull(propose().getId());
    }
}
