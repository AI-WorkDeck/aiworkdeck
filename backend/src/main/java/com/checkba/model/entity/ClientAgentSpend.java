// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import java.time.Instant;

/**
 * What one client's questions cost the paying lawyer in one calendar month, a cautious estimate (dev-board#3010).
 * Kept when the assistant is deleted or republished, so that neither resets the month, and when the case is deleted (ProjectDeletionRetention).
 */
@Entity @Table(name="client_agent_spend", uniqueConstraints=@UniqueConstraint(columnNames={"project_id","client_user_id","spend_month"}))
@lombok.Data
public class ClientAgentSpend {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
 @Column(name="project_id",nullable=false) private Long projectId;
 @Column(name="client_user_id",nullable=false) private Long clientUserId;
 /** "2026-12", in the time zone of the site. */
 @Column(name="spend_month",nullable=false,length=7) private String month;
 @Column(nullable=false,length=3) private String currency;
 /** Millionths of one unit of the currency, including what is held for a question still being answered. */
 @Column(name="used_micros",nullable=false) private long usedMicros;
 /** The estimated cost of the last question that did not fit into what is left; null = as far as we know the next one can be answered. */
 @Column(name="refused_micros") private Long refusedMicros;
 /** The reminder the lawyer has been given: 0, 80, 90 (a question did not fit) or 100. Whether questions can be answered now is {@code refusedMicros} and the amounts. */
 @Column(name="notice_level",nullable=false) private int noticeLevel;
 @Column(name="notice_at") private Instant noticeAt;
 @Column(name="read_at") private Instant readAt;
}
