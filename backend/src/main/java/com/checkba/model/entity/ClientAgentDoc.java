// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;

/** One note of the knowledge a lawyer published to a client agent (a snapshot, replaced on every publish). */
@Entity @Table(name="client_agent_doc", indexes=@Index(columnList="agent_id"))
@lombok.Data
public class ClientAgentDoc {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
 @Column(name="agent_id",nullable=false) private Long agentId;
 @Column(nullable=false,length=500) private String path;
 @Column(nullable=false,columnDefinition="TEXT") private String content;
}
