// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 删掉的案卷还要再清的东西（dev-board#3020）。和删除在同一个事务里写入：删除没成就没有这一行，
 * 成了就一定有，重启后也能接着清。由 {@code ProjectCleanupService} 清完并过了观察期后划掉。
 */
@Entity
@Data
@Table(name = "project_cleanup")
public class ProjectCleanup {
    @Id
    @Column(name = "project_id")
    private Long projectId;
    /** 目录、会话和父行的编号（JSON）；没有文件名和正文。 */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String payload;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
