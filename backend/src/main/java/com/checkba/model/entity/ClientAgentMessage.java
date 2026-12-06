// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import java.time.Instant;

/** One line of a client's conversation with a client agent: the client's question, the AI's reply, or the lawyer's. */
@Entity @Table(name="client_agent_message", indexes={@Index(columnList="agent_id,client_user_id,id"), @Index(columnList="client_user_id,created_at")})
@lombok.Data
public class ClientAgentMessage {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
 @Column(name="agent_id",nullable=false) private Long agentId;
 @Column(name="project_id",nullable=false) private Long projectId;
 @Column(name="client_user_id",nullable=false) private Long clientUserId;
 /** CLIENT, AI or LAWYER. */
 @Column(nullable=false,length=16) private String role;
 @Column(nullable=false,length=8000) private String text;
 /** pending (AI still answering), done or failed. */
 @Column(nullable=false,length=16) private String status;
 /** For AI lines: ANSWERED or ESCALATED. */
 @Column(length=16) private String outcome;
 @Column(length=32) private String reason;
 @Column(name="sources_json",length=2000) private String sourcesJson;
 @Column(name="escalation_id") private Long escalationId;
 @Column(name="client_message_id",length=64) private String clientMessageId;
 @Column(name="author_name",length=100) private String authorName;
 @Column(name="created_at",nullable=false) private Instant createdAt;
}
