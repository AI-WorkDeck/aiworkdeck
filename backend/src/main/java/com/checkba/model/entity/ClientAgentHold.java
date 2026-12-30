// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import java.time.Instant;

/**
 * One model call for a client's question and the money set aside for it (dev-board#3010). The question's main and second
 * model have a row each. Written before the model is asked, so that a request whose server died can be told from others.
 * {@link ClientAgentSpend#getUsedMicros()} holds {@code mostMicros} of every open row and {@code countedMicros} of every settled one.
 */
@Entity @Table(name="client_agent_hold", indexes={@Index(columnList="project_id,spend_month"), @Index(columnList="state,created_at")})
@lombok.Data
public class ClientAgentHold {
 /** Set aside, the model has not been asked / asked, the outcome is not known / counted for good. */
 public static final String HELD = "HELD", SENT = "SENT", SETTLED = "SETTLED";

 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
 @Column(name="project_id",nullable=false) private Long projectId;
 @Column(name="client_user_id",nullable=false) private Long clientUserId;
 @Column(name="spend_month",nullable=false,length=7) private String month;
 @Column(name="agent_id",nullable=false) private Long agentId;
 @Column(nullable=false,length=200) private String model;
 /** The price this call is settled with, whatever the catalogue says by then: millionths of a unit per token. */
 @Column(name="input_price",nullable=false) private double inputPrice;
 @Column(name="output_price",nullable=false) private double outputPrice;
 @Column(nullable=false) private boolean tiered;
 @Column(name="most_micros",nullable=false) private long mostMicros;
 @Column(nullable=false,length=16) private String state;
 @Column(name="counted_micros") private Long countedMicros;
 /** Counted at the most it can have cost, because nobody told us what it really used. */
 @Column(nullable=false) private boolean estimated;
 @Column(name="created_at",nullable=false) private Instant createdAt;
 @Column(name="sent_at") private Instant sentAt;
 @Column(name="settled_at") private Instant settledAt;
}
