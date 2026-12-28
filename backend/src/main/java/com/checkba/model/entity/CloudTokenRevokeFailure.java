// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;

/**
 * 应用内注销时没能在对方服务器作废的云端连接设备令牌（dev-board#2701）：留给运维去那台服务器上撤。
 * 只记服务器地址与对方的令牌行 id，不记令牌本身、不记注销人的编号或用户名。
 */
@Entity
@Table(name = "cloud_token_revoke_failure")
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
public class CloudTokenRevokeFailure {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @EqualsAndHashCode.Include
    private Long id;

    @Column(nullable = false, length = 255)
    private String serverUrl;

    /** 对方服务器上的设备令牌行 id；旧连接没有记，为空。 */
    @Column
    private Long tokenId;

    @Column(nullable = false)
    private LocalDateTime createdAt;
}
