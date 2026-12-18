// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 交办已经见过的文件（dev-board#2509）：同一个文件（uid）对一条交办最多触发一次，
 * 同样的内容（sha256）换个 uid 也不再触发。按 uid 查走唯一键的前缀，按内容查走 idx_assignment_seen_sha。
 */
@Entity
@Table(name = "assistant_assignment_seen_file",
        uniqueConstraints = @UniqueConstraint(name = "uk_assignment_seen_file",
                columnNames = {"assignment_id", "file_uid", "sha256"}),
        indexes = @Index(name = "idx_assignment_seen_sha", columnList = "assignment_id, sha256"))
@Getter @Setter
public class AssistantAssignmentSeenFile {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false) private Long assignmentId;
    /** ProjectFile.uid；旧行没有 uid 时用 "id:" + 行 id。 */
    @Column(length = 64, nullable = false) private String fileUid;
    @Column(length = 64, nullable = false) private String sha256;
    private Long runId;
    @Column(nullable = false) private LocalDateTime createdAt;
}
