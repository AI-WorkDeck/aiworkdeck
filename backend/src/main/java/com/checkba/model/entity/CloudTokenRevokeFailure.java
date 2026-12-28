// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.EqualsAndHashCode;
import java.time.LocalDateTime;

/**
 * 应用内注销时没能在对方服务器作废的云端连接设备令牌（dev-board#2701）：留给运维去那台服务器上撤。
 * 只记服务器标识（scheme://host[:port]，见 {@code CloudSyncService.serverIdentifier}）、对方的令牌行 id 与固定的失败类别；
 * 不记完整地址、令牌本身、对方回包或异常文字，不记注销人的编号或用户名。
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

    /** scheme://host[:port]，不含用户名口令、路径与查询。 */
    @Column(nullable = false, length = 255)
    private String server;

    /** {@code CloudSyncService.RevokeOutcome} 的名字，固定几种。 */
    @Column(nullable = false, length = 32)
    private String failureKind;

    /** 对方服务器上的设备令牌行 id；旧连接没有记，为空。 */
    @Column
    private Long tokenId;

    @Column(nullable = false)
    private LocalDateTime createdAt;
}
