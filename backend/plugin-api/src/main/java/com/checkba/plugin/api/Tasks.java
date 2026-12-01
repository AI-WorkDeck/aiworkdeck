// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.plugin.api;

import java.time.LocalDate;
import java.util.List;

/** 项目事项（日历任务）。需 manifest 声明 {@code tasks} 权限；以当前调用用户身份创建，须有项目写权限。 */
public interface Tasks {
    /**
     * 新建一条项目事项，返回事项 id。随手工作区（SCRATCH）项目一律拒绝。
     *
     * @param fileIds 关联的本项目文件，可为 null
     */
    long create(long projectId, String title, String notes, LocalDate dueDate, List<Long> fileIds);
}
