// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.AiAssistantFiles;

import java.util.Set;

/**
 * 一次交办运行可以读的文件（复审 16 R16-2）：本项目的案卷文件，与提示词里列的同一口径——不含文件夹、AI 助手文件
 * （包括交办自己以前的产出）、脱敏恢复包与映射表。这是读取的边界，不只是显示：运行不能把自己以前的草稿当证据读回来。
 */
public final class AssignmentRunFiles {

    private AssignmentRunFiles() {}

    /** aiSubtree：本项目 AI 助手文件夹整棵子树的行号（{@link AiAssistantFiles#subtreeIds}）。 */
    public static boolean excluded(ProjectFile f, Set<Long> aiSubtree) {
        return f == null || Boolean.TRUE.equals(f.getIsFolder()) || "folder".equalsIgnoreCase(f.getFileType())
                || (aiSubtree != null && aiSubtree.contains(f.getId()))
                || !com.checkba.service.ProjectFileAccessService.canAiRead(f)
                || AssignmentEngine.underAssistantFolderByPath(f) || AssignmentEngine.sensitive(f);
    }

    /** 文件行上登记着是交办运行写出来的：挪出 AI 助手文件夹也认得。 */
    public static boolean writtenByRun(ProjectFile f) {
        return AssignmentOutputs.hasRunId(f.getMetaJson());
    }

    /** 单个文件判断（读取工具用）：在不在这次运行可读的范围里。 */
    public static boolean inRunSet(ProjectFile f, ProjectFileRepository files) {
        if (f == null || Boolean.TRUE.equals(f.getIsFolder()) || "folder".equalsIgnoreCase(f.getFileType())) return false;
        if (AssignmentEngine.underAssistantFolderByPath(f) || AssignmentEngine.sensitive(f)) return false;
        return files == null || !AiAssistantFiles.contains(f, files);
    }
}
