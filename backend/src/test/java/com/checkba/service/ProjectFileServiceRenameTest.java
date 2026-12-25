// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 重命名的同名校验必须按「补完后缀之后的最终名字」来查重：
 * 用户只填主名（"summary"）时后缀会被自动补回（"summary.pdf"），
 * 若查重仍拿裸名字去查，就会放过与既有 "summary.pdf" 的碰撞——
 * 两条同名记录不说，物理路径也由名字派生，会把别人的文件内容覆盖掉。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProjectFileServiceRenameTest {

    @Mock
    private ProjectFileRepository projectFileRepository;
    @Mock
    private com.checkba.service.ai.ProjectRagService projectRagService;
    @Mock
    private com.checkba.storage.StorageServiceFactory storageServiceFactory;
    @Mock
    private com.checkba.service.telemetry.TelemetryService telemetryService;

    @InjectMocks
    private ProjectFileService projectFileService;

    private static final long PROJECT_ID = 1L;
    private static final long PARENT_ID = 5L;
    private static final long FILE_A = 100L;

    private ProjectFile fileA() {
        ProjectFile f = new ProjectFile();
        f.setId(FILE_A);
        f.setProjectId(PROJECT_ID);
        f.setParentId(PARENT_ID);
        f.setIsFolder(false);
        f.setName("report.pdf");
        f.setFileType("pdf");
        return f;
    }

    @Test
    void 补后缀后与既有文件同名应当报错() {
        when(projectFileRepository.findById(FILE_A)).thenReturn(Optional.of(fileA()));
        // 同目录下已存在另一份 summary.pdf
        when(projectFileRepository.existsByProjectIdAndParentIdAndNameAndIdNot(
                PROJECT_ID, PARENT_ID, "summary.pdf", FILE_A)).thenReturn(true);
        when(projectFileRepository.save(any(ProjectFile.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> projectFileService.rename(FILE_A, "summary", 1L));
        org.junit.jupiter.api.Assertions.assertTrue(ex.getMessage().contains("summary"));
    }

    @Test
    void 不与他人碰撞时补后缀重命名仍应成功() {
        when(projectFileRepository.findById(FILE_A)).thenReturn(Optional.of(fileA()));
        when(projectFileRepository.save(any(ProjectFile.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        ProjectFile renamed = projectFileService.rename(FILE_A, "summary", 1L);
        assertEquals("summary.pdf", renamed.getName());
    }

    @Test
    void 带项目的改名要求文件属于该项目且调用人能写() {
        ProjectMemberService members = org.mockito.Mockito.mock(ProjectMemberService.class);
        projectFileService.setProjectMembers(members);
        when(members.hasWritePermission(PROJECT_ID, 1L)).thenReturn(true);
        when(members.hasWritePermission(2L, 2L)).thenReturn(true);
        when(projectFileRepository.findById(FILE_A)).thenReturn(Optional.of(fileA()));
        when(projectFileRepository.save(any(ProjectFile.class))).thenAnswer(inv -> inv.getArgument(0));

        String missing = assertThrows(IllegalArgumentException.class,
                () -> projectFileService.rename(PROJECT_ID, 999L, "summary", 1L)).getMessage();
        for (Long[] c : new Long[][]{{2L, 2L}, {PROJECT_ID, 2L}, {PROJECT_ID, null}, {null, 1L}}) {
            assertEquals(missing.replace("999", "N"), assertThrows(IllegalArgumentException.class,
                    () -> projectFileService.rename(c[0], FILE_A, "summary", c[1])).getMessage().replace("" + FILE_A, "N"));
        }
        ProjectFile trashed = fileA();
        trashed.setIsDeleted(true);
        when(projectFileRepository.findById(101L)).thenReturn(Optional.of(trashed));
        assertEquals(missing.replace("999", "N"), assertThrows(IllegalArgumentException.class,
                () -> projectFileService.rename(PROJECT_ID, 101L, "summary", 1L)).getMessage().replace("101", "N"));
        org.mockito.Mockito.verify(projectFileRepository, org.mockito.Mockito.never()).save(any());
        assertEquals("summary.pdf", projectFileService.rename(PROJECT_ID, FILE_A, "summary", 1L).getName());
    }
}
