// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * Per-conversation AI account binding (0.100.0 items 735 + 920).
 *
 * <p>Only stores non-secret provider identifiers ({@code "official"} or an {@code OwnAiProvider} ID
 * such as {@code "deepseek"} or {@code "claude-plan"}). API keys and plan credentials never touch the DB.
 */
@Entity
@Table(name = "conversation_ai_account")
public class ConversationAiAccount {

    @Id
    @Column(name = "conversation_id", length = 64, nullable = false)
    private String conversationId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "provider", length = 64, nullable = false)
    private String provider;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public ConversationAiAccount() {}

    public ConversationAiAccount(String conversationId, Long userId, String provider, LocalDateTime updatedAt) {
        this.conversationId = conversationId;
        this.userId = userId;
        this.provider = provider;
        this.updatedAt = updatedAt;
    }

    public String getConversationId() { return conversationId; }
    public void setConversationId(String conversationId) { this.conversationId = conversationId; }

    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }

    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
