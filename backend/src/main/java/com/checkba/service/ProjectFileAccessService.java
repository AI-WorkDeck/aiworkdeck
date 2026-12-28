// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/** File visibility is always subordinate to current project membership. */
@Service
@RequiredArgsConstructor
public class ProjectFileAccessService {
    public static final String UNAVAILABLE_MESSAGE = "抱歉文件还在准备中，请联系您的律师。";

    private final ProjectMemberService members;
    private final UserRepository users;
    private final ProjectFileRepository files;

    public static class FileAccessDeniedException extends IllegalArgumentException {
        public FileAccessDeniedException() { super(UNAVAILABLE_MESSAGE); }
    }

    public boolean isClient(Long projectId, Long userId) {
        if (projectId == null || userId == null) return true;
        if (members.isClient(projectId, userId)) return true;
        // A global customer account must not gain staff access through a default project role.
        return users.findById(userId)
                .map(user -> "CLIENT".equalsIgnoreCase(user.getRole()))
                .orElse(true);
    }

    public boolean canRead(ProjectFile file, Long userId) {
        if (file == null || userId == null || file.getProjectId() == null
                || Boolean.TRUE.equals(file.getIsDeleted())
                || !members.hasReadPermission(file.getProjectId(), userId)) return false;
        if (!isClient(file.getProjectId(), userId)) return true;
        // dev-board#2084: AI 助手文件（计划/任务清单）对客户一律不可读，即使被标过客户可见。
        return (Objects.equals(file.getUserId(), userId) || Boolean.TRUE.equals(file.getClientVisible()))
                && !AiAssistantFiles.contains(file, files);
    }

    /** Resolve project membership and role once for a single list/search request, never across requests. */
    public Predicate<ProjectFile> readFilterForProject(Long projectId, Long userId) {
        boolean readable = projectId != null && userId != null && members.hasReadPermission(projectId, userId);
        boolean client = readable && isClient(projectId, userId);
        Set<Long> aiAssistant = client ? AiAssistantFiles.subtreeIds(projectId, files) : Set.of();
        return file -> readable && file != null && Objects.equals(projectId, file.getProjectId())
                && !Boolean.TRUE.equals(file.getIsDeleted())
                && (!client || ((Objects.equals(file.getUserId(), userId)
                    || Boolean.TRUE.equals(file.getClientVisible()))
                    && !aiAssistant.contains(file.getId())));
    }

    public void requireRead(ProjectFile file, Long userId) {
        if (!canRead(file, userId)) throw new FileAccessDeniedException();
    }

    /** 可以往这个项目里加文件的人：有写权限的律师侧成员。 */
    public boolean canAddFiles(Long projectId, Long userId) {
        return projectId != null && userId != null && !isClient(projectId, userId) && members.hasWritePermission(projectId, userId);
    }

    public boolean canManageAccess(ProjectFile file, Long userId) {
        return canRead(file, userId) && !Boolean.TRUE.equals(file.getIsFolder())
                && !isClient(file.getProjectId(), userId)
                && members.hasWritePermission(file.getProjectId(), userId)
                && !AiAssistantFiles.contains(file, files);
    }

    @Transactional
    public ProjectFile setClientVisible(ProjectFile file, Long userId, boolean visible) {
        requireRead(file, userId);
        if (isClient(file.getProjectId(), userId)
                || !members.hasWritePermission(file.getProjectId(), userId)) {
            throw new FileAccessDeniedException();
        }
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            throw new IllegalArgumentException("请为具体文件设置客户访问权限");
        }
        if (visible && AiAssistantFiles.contains(file, files)) {
            throw new IllegalArgumentException(AiAssistantFiles.refusal());
        }
        file.setClientVisible(visible);
        return files.save(file);
    }
}
