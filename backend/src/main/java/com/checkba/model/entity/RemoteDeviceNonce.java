// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

/** 远程请求用过的一次性编号（dev-board#1918）：主键冲突就是重复请求。落库是为了重启后仍然认得。 */
@Entity
@Table(name = "remote_device_nonce", indexes = @Index(name = "idx_remote_device_nonce_expires", columnList = "expires_at"))
@Getter @Setter
public class RemoteDeviceNonce {
    /** 设备 id + 编号的十六进制。 */
    @Id @Column(length = 96) private String id;
    @Column(name = "expires_at", nullable = false) private long expiresAt;
}
