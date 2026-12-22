// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 助理记住的一件事（dev-board#2588）。只在本机，与 memory_entry / 记忆文档无关。 */
@Entity
@Table(name = "user_assistant_memory", indexes = @Index(name = "idx_assistant_memory", columnList = "assistant_id"))
@Getter @Setter
public class UserAssistantMemory {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false) private Long assistantId;
    @Column(length = 500, nullable = false) private String text;
    /** 在哪段对话里记下的；空 = 用户在「记忆」页自己写的。 */
    @Column(length = 64) private String sourceConversationId;
    @Column(nullable = false) private LocalDateTime createdAt;
    @Column(nullable = false) private LocalDateTime updatedAt;
    @Column(nullable = false) private Boolean deleted = false;
}
