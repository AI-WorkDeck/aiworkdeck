// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.Instant;

/**
 * 云端（server 模式）每个用户自己的跨境单独同意（dev-board#2650）。桌面本机的那份在 system_setting 里，两份互不相认。
 * 撤回只写 {@code withdrawnAt}：什么时候、对哪一版告知同意过要查得到。
 */
@Entity
@Table(name = "user_cross_border_consent")
@Data
public class UserCrossBorderConsent {

    /** app_users.id：一人一行。 */
    @Id
    private Long userId;

    @Column(nullable = false, length = 32)
    private String site;

    @Column(nullable = false, length = 32)
    private String noticeVersion;

    @Column(nullable = false)
    private Instant consentAt;

    private Instant withdrawnAt;
}
