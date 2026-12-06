// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import java.time.Instant;

/** A client question the agent handed to the lawyer: the lawyer's to-do (dev-board#1896). */
@Entity @Table(name="client_agent_escalation", indexes={@Index(columnList="project_id,status,id"), @Index(columnList="status,id")})
@lombok.Data
public class ClientAgentEscalation {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
 @Column(name="agent_id",nullable=false) private Long agentId;
 @Column(name="project_id",nullable=false) private Long projectId;
 @Column(name="client_user_id",nullable=false) private Long clientUserId;
 @Column(name="client_name",length=100) private String clientName;
 @Column(name="question_message_id",nullable=false) private Long questionMessageId;
 @Column(nullable=false,length=4000) private String question;
 @Column(nullable=false,length=32) private String reason;
 @Column(length=300) private String detail;
 /** OPEN or DONE. */
 @Column(nullable=false,length=16) private String status;
 @Column(length=4000) private String reply;
 @Column(name="handled_by") private Long handledBy;
 @Column(name="created_at",nullable=false) private Instant createdAt;
 @Column(name="handled_at") private Instant handledAt;
 @Column(name="read_at") private Instant readAt;
}
