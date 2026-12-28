// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.storage.StorageServiceFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Locale;

/**
 * 「导出对外稿 → 清洁稿」（dev-board#2460）：从一份 Word 生成接受全部修订、去掉批注的新文件，
 * 放进指定文件夹（通常是「对外」）。源文件不动；同名时按项目惯例自动改名。
 */
@Service
@RequiredArgsConstructor
public class ProjectFileCleanCopyService {

    private final ProjectFileService projectFileService;
    private final ProjectFileRepository projectFileRepository;
    private final ProjectFileAccessService fileAccess;
    private final StorageServiceFactory storageServiceFactory;

    public record CleanCopy(ProjectFile file, int revisions, int comments) { }

    @Transactional
    public CleanCopy create(Long projectId, Long fileId, Long parentId, String name, Long userId) {
        ProjectFile source = projectFileService.getFile(fileId);
        if (!projectId.equals(source.getProjectId()) || Boolean.TRUE.equals(source.getIsDeleted())
                || Boolean.TRUE.equals(source.getIsFolder())) {
            throw new IllegalArgumentException(LangText.of("文件不存在或不属于该项目", "File does not exist or does not belong to this project"));
        }
        fileAccess.requireRead(source, userId);
        if (!source.getName().toLowerCase(Locale.ROOT).endsWith(".docx")) {
            throw new IllegalArgumentException(LangText.of("清洁稿只支持 .docx 文件", "A clean copy needs a .docx file"));
        }
        if (parentId != null) {
            ProjectFile parent = projectFileService.getFile(parentId);
            if (!projectId.equals(parent.getProjectId()) || Boolean.TRUE.equals(parent.getIsDeleted())
                    || !Boolean.TRUE.equals(parent.getIsFolder())) {
                throw new IllegalArgumentException(LangText.of("目标文件夹不存在", "Target folder does not exist"));
            }
        }
        String target = StringUtils.hasText(name) ? name.trim() : source.getName();
        if (target.contains("/") || target.contains("\\") || !target.toLowerCase(Locale.ROOT).endsWith(".docx")) {
            throw new IllegalArgumentException(LangText.of("文件名不合法", "Invalid file name"));
        }
        DocxCleanCopy.Result clean;
        try {
            clean = DocxCleanCopy.apply(projectFileService.getFileBytes(source.getId()));
        } catch (IOException e) {
            throw new IllegalArgumentException(LangText.of("读不出这份 Word，没能生成清洁稿", "Could not read this Word file to make a clean copy"), e);
        }
        byte[] bytes = clean.bytes();
        ProjectFile created = projectFileService.createFile(projectId, parentId, target, "docx", (long) bytes.length,
                null, projectFileService.generateWpsFileId(projectId), userId, ProjectFileService.ConflictPolicy.RENAME);
        try {
            storageServiceFactory.getStorageService().save(created.getFilePath(), new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            try {
                storageServiceFactory.getStorageService().delete(created.getFilePath());
            } catch (Exception ignored) {
            }
            throw new IllegalArgumentException(LangText.of("保存清洁稿失败", "Failed to save the clean copy"), e);
        }
        ProjectFileAccessService.inheritAiBlock(projectFileRepository, created, source);
        created.setFileSize((long) bytes.length);
        created.setUpdatedAt(LocalDateTime.now());
        return new CleanCopy(projectFileRepository.save(created), clean.revisions(), clean.comments());
    }
}
