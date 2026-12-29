// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import java.time.Instant;

/** A lawyer's client Q&A agent for one case, as published to the case server (dev-board#1896). */
@Entity @Table(name="client_agent", uniqueConstraints=@UniqueConstraint(columnNames="project_id"))
@org.hibernate.annotations.DynamicUpdate // changing the limit must not write back a balance reminder an answer has just cleared
@lombok.Data
public class ClientAgent {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
 @Column(name="project_id",nullable=false) private Long projectId;
 /** The lawyer who last published it; answers are billed to this account's platform key. */
 @Column(name="owner_user_id",nullable=false) private Long ownerUserId;
 @Column(name="definition_json",nullable=false,columnDefinition="TEXT") private String definitionJson;
 /** ACTIVE or PAUSED. */
 @Column(nullable=false,length=16) private String status;
 @Column(nullable=false) private int version;
 @Column(name="doc_count",nullable=false) private int docCount;
 @Column(name="total_chars",nullable=false) private long totalChars;
 @Column(name="published_at",nullable=false) private Instant publishedAt;
 @Column(name="updated_at",nullable=false) private Instant updatedAt;
 /** What one client may cost per calendar month, in hundredths; 0 = the AI answers nobody; null = published before limits existed, the default applies (dev-board#3010). */
 @Column(name="client_monthly_limit_cents") private Integer clientMonthlyLimitCents;
 /** When the lawyers of an older assistant were told once that the default limit now applies. */
 @Column(name="limit_notice_at") private Instant limitNoticeAt;
 @Column(name="limit_notice_read_at") private Instant limitNoticeReadAt;
 /** Since when the paying lawyer's balance is too low to answer; null once an answer went through. */
 @Column(name="no_balance_at") private Instant noBalanceAt;
 @Column(name="no_balance_read_at") private Instant noBalanceReadAt;
}
