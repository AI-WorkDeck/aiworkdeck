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
 * 这里只有现在的回答，会被下一次盖掉；每次同意、撤回的留痕在 {@link UserCrossBorderConsentRecord}。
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

    /** 从来没有同意过、直接说「不」的人为空。 */
    private Instant consentAt;

    /** 有值 = 这个人现在的回答是「不」（撤回，或被问到时没有同意）。 */
    private Instant withdrawnAt;

    /** true = 这一行里的回答都已经留痕；空 = 有留痕之前写下的，还要补记。 */
    private Boolean recorded;
}
