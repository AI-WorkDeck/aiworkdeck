// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 用户自己的一个助理（dev-board#2588）。契约见 docs/superpowers/specs/2026-12-22-assistants-api-contract.md。 */
@Entity
@Table(name = "user_assistant", indexes = {
        @Index(name = "idx_user_assistant_user", columnList = "user_id"),
        @Index(name = "idx_user_assistant_home", columnList = "home_project_id")
})
@Getter @Setter
public class UserAssistant {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false) private Long userId;
    @Column(length = 40, nullable = false) private String name;
    /** {@code <tone>:<glyph>}；空 = 没选过，显示时取名字首字。 */
    @Column(length = 32) private String avatar;
    @Column(columnDefinition = "TEXT") private String persona;
    @Column(length = 24) private String templateKey;
    @Column(nullable = false) private Boolean isDefault = false;
    /** 负责本人全部案件（含以后新建的）；为假时看 {@link UserAssistantMatter}。 */
    @Column(nullable = false) private Boolean coversAll = false;
    /** 隐藏的自有工作区（{@link Project#ASSISTANT}），它的对话落在这里。 */
    @Column(nullable = false) private Long homeProjectId;
    @Column(nullable = false) private Boolean deleted = false;
    @Column(nullable = false) private LocalDateTime createdAt;
    @Column(nullable = false) private LocalDateTime updatedAt;
}
