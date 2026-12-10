// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;

import java.util.*;

/**
 * AI 助手文件夹（项目根下的「AI Assistant Files/&lt;会话&gt;/」，计划与任务清单）是律师自己的工作底稿
 * （dev-board#2084）：留在律师的资源管理器里、计划审阅按路径照常解析，但不许进任何面向客户或对外的出口——
 * 客户可读范围、压缩包、存入知识库、IM 发送、AI 检索。识别口径与 {@link ProjectOverviewService} 一致：
 * 项目根下（parentId 为 null）的同名文件夹，及其整棵子树。
 */
public final class AiAssistantFiles {
    private AiAssistantFiles() {}

    /** 库里的真名；界面显示名「AI 助手文件」只是显示层。 */
    public static final String FOLDER_NAME = "AI Assistant Files";

    /** 沿父链走到根：根是这个文件夹（含它自身）即为 AI 助手文件。成环/断链按「不是」处理。 */
    public static boolean contains(ProjectFile file, ProjectFileRepository files) {
        ProjectFile current = file;
        Set<Long> visited = new HashSet<>();
        for (int depth = 0; current != null && depth < 64; depth++) {
            if (current.getId() != null && !visited.add(current.getId())) return false;
            if (current.getParentId() == null) return isRoot(current);
            current = files.findById(current.getParentId()).orElse(null);
        }
        return false;
    }

    /** 一次取项目骨架，返回 AI 助手文件夹整棵子树的 id；列表/搜索/打包按它过滤，不逐个查父链。 */
    public static Set<Long> subtreeIds(Long projectId, ProjectFileRepository files) {
        if (projectId == null) return Set.of();
        List<Object[]> rows = files.findTreeSkeletonByProjectId(projectId);
        if (rows == null || rows.isEmpty()) return Set.of();
        Map<Long, List<Long>> childrenOf = new HashMap<>();
        Deque<Long> queue = new ArrayDeque<>();
        for (Object[] r : rows) {
            Long id = (Long) r[0];
            Long parentId = (Long) r[1];
            childrenOf.computeIfAbsent(parentId, k -> new ArrayList<>()).add(id);
            if (parentId == null && Boolean.TRUE.equals(r[2]) && FOLDER_NAME.equals(r[3])) queue.add(id);
        }
        Set<Long> excluded = new HashSet<>();
        while (!queue.isEmpty()) {
            Long id = queue.poll();
            if (!excluded.add(id)) continue;
            queue.addAll(childrenOf.getOrDefault(id, List.of()));
        }
        return excluded;
    }

    private static boolean isRoot(ProjectFile f) {
        return Boolean.TRUE.equals(f.getIsFolder()) && FOLDER_NAME.equals(f.getName());
    }

    /** 拒绝把 AI 助手文件交给客户或带出项目时的统一提示。 */
    public static String refusal() {
        return LangText.of("AI 助手文件是律师的工作底稿，不能共享给客户或导出。",
                "AI Assistant Files are the lawyer's working notes and can't be shared with clients or exported.");
    }
}
