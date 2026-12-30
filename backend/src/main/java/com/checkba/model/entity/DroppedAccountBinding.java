// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 余额等请求遇到官网 NOT_FOUND、绑定自愈被清掉的那行账户关联（dev-board#2701 复审 P1）。
 *
 * <p>只给官网注销通知（{@code SignInChangeService}）用：通知晚于自愈到达时，凭这里仍能找到本机账号、
 * 按注销删干净。<b>不参与任何身份解析</b>——登录、余额、充值一律只看 {@code account_binding}，
 * 这里的行不能让人重新登进这个账号。账号删除时随之删除。
 */
@Entity
@Table(name = "dropped_account_binding",
        uniqueConstraints = @UniqueConstraint(columnNames = {"external_account_id"}),
        indexes = @Index(columnList = "user_id"))
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
public class DroppedAccountBinding {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @EqualsAndHashCode.Include
    private Long id;

    @Column(nullable = false, length = 128)
    private String externalAccountId;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false)
    private LocalDateTime droppedAt;
}
