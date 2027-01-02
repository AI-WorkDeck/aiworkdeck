// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/** 云端协作的长期设备令牌。库里只存 SHA-256，明文只在发放时返回一次。 */
@Entity
@Table(name = "device_token",
        uniqueConstraints = @UniqueConstraint(columnNames = {"token_hash"}))
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
public class DeviceToken {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @EqualsAndHashCode.Include
    private Long id;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false, length = 64)
    private String tokenHash;

    @Column(length = 128)
    private String name;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    private LocalDateTime lastUsedAt;

    /** 换出本令牌的官网账户 Key 的 SHA-256（不可逆）；非账户桥接签发、或本列上线前签发的为 null。 */
    @Column(length = 64)
    private String accountKeyHash;

    /** 撤销时间（非空 = 已撤销；保留行与历史字段用于审计取证，认证一律拒认且不再更新 lastUsedAt）。 */
    private LocalDateTime revokedAt;
}
