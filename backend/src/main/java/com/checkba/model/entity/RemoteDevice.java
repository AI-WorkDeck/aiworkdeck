// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.time.LocalDateTime;

/** 电脑主人允许远程访问的一台设备（dev-board#1918）。只存在这台电脑上，云端没有这份名单；撤销就是删掉这一行。 */
@Entity
@Table(name = "remote_device")
@Getter @Setter
public class RemoteDevice {
    /** 公钥的哈希（RemoteDeviceProof.keyId）。 */
    @Id @Column(length = 64) private String id;
    @Column(nullable = false, length = 64) private String publicKey;
    @Column(nullable = false, length = 64) private String name;
    /** 允许时登录的账户（站点 + 账户 id）和这台电脑的编号：换了哪一个都不算数。 */
    @Column(nullable = false, length = 160) private String accountScope;
    @Column(nullable = false, length = 64) private String desktopId;
    @Column(nullable = false) private LocalDateTime allowedAt;
    @Column(nullable = false) private LocalDateTime lastUsedAt;
}
