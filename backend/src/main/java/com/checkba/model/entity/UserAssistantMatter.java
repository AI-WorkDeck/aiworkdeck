// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 助理负责的一个案件（dev-board#2588），只在 {@code coversAll=false} 时生效。删案件时一起删（dev-board#3020）；更早留下的残行在读取时过滤。 */
@Entity
@Table(name = "user_assistant_matter",
        indexes = @Index(name = "idx_assistant_matter_project", columnList = "project_id"),
        uniqueConstraints = @UniqueConstraint(name = "uk_assistant_matter", columnNames = {"assistant_id", "project_id"}))
@Getter @Setter
public class UserAssistantMatter {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false) private Long assistantId;
    @Column(nullable = false) private Long projectId;
    @Column(nullable = false) private LocalDateTime createdAt;
}
