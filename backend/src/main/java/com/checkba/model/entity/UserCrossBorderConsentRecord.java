// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;

import java.time.Instant;
import java.util.UUID;

/**
 * 云端跨境单独同意的留痕（dev-board#2650）：每次同意、每次撤回各一行，只增不改，作为取得同意的证明。
 * 现在算不算同意只看 {@link UserCrossBorderConsent}，不看这里。字段与官网 {@code web_ai_consent} 一致，不许加电脑名、IP、邮箱。
 * 账户注销时只写上 {@code closedAt}（与当时还空着的账户编号），满三年删除（{@code CrossBorderConsentRecordService}）。
 */
@Entity
@Table(name = "user_cross_border_consent_record",
        indexes = {@Index(name = "idx_cross_border_record_user", columnList = "user_id"),
                @Index(name = "idx_cross_border_record_account", columnList = "account_id")})
@Getter
public class UserCrossBorderConsentRecord {

    /** 随机编号，不与任何别的表关联。 */
    @Id
    @Column(length = 36, updatable = false)
    private String id;

    /** app_users.id：一个人的全部记录靠它归在一起，换绑、解绑官网账户都不变。 */
    @Column(nullable = false, updatable = false)
    private Long userId;

    /** 回答当时绑定的官网账户编号；当时还没绑定的为空，注销时补上。注销后靠它对上是谁。 */
    @Column(length = 128)
    private String accountId;

    /** yes 同意；no 撤回。从来没有同意过就说「不」的不留。 */
    @Column(nullable = false, length = 3, updatable = false)
    private String answer;

    @Column(nullable = false, updatable = false)
    private Instant answeredAt;

    @Column(nullable = false, updatable = false)
    private Instant receivedAt;

    @Column(nullable = false, length = 32, updatable = false)
    private String noticeVersion;

    /** cloud：登录云端时给的回答（Office / WPS 插件等）。 */
    @Column(nullable = false, length = 16, updatable = false)
    private String source;

    /** live 当时记下；backfill 有这张表之前的回答，后来补记。 */
    @Column(nullable = false, length = 16, updatable = false)
    private String kind;

    /** 账户注销的时间；三年从这里起算。没有注销的为空。 */
    private Instant closedAt;

    protected UserCrossBorderConsentRecord() {}

    public UserCrossBorderConsentRecord(Long userId, String accountId, String answer, Instant answeredAt, Instant receivedAt, String noticeVersion, String kind) {
        this.id = UUID.randomUUID().toString();
        this.userId = userId;
        this.accountId = accountId;
        this.answer = answer;
        this.answeredAt = answeredAt;
        this.receivedAt = receivedAt;
        this.noticeVersion = noticeVersion;
        this.source = "cloud";
        this.kind = kind;
    }
}
