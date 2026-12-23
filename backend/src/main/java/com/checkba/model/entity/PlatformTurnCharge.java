// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * What the website charged for one turn (dev-board#2632), kept so that Recent Usage still knows it after a restart.
 * Written only from answers of the website's turn-cost record; display only, never used to charge.
 */
@Entity
@Table(name = "platform_turn_charge")
@Data
public class PlatformTurnCharge {

    /** Same tag as {@link TokenUsage#getTurnTag()}. */
    @Id
    @Column(length = 32)
    private String turnTag;

    /**
     * False: the newest answer said that calls of the turn are unfinished or not priced per turn, so there is no amount.
     * The record stays, so that an older answer that arrives later cannot bring its amount back.
     */
    @Column(nullable = false)
    private Boolean settled;

    /** Same as {@link TokenUsage#getBilledTo()}: who was asked about. */
    @Column(length = 96)
    private String billedTo;

    /** Millionths of {@link #currency}. */
    @Column(nullable = false)
    private Long micros;

    /** The part of micros paid by a subscription or by Baoqingtian points, not by the wallet. */
    @Column(nullable = false)
    private Long nonWalletMicros;

    @Column(nullable = false, length = 3)
    private String currency;

    /** Billed calls in the amount; can be more than the recorded rows (helper calls are not all recorded). */
    @Column(nullable = false)
    private Integer calls;

    /** International: calls this app knows of, also after a restart. Fewer billed calls means the amount is not complete. */
    @Column(nullable = false)
    private Integer knownCalls = 0;

    /** International: when the first call was answered. */
    @Column
    private LocalDateTime startedAt;

    /** "subscription" or "bqt" when all of it was paid that way, else null. */
    @Column(length = 16)
    private String paidBy;

    /** The turn also made a presentation, which the website cannot assign to a turn. */
    @Column(nullable = false)
    private Boolean partial;

    @Column(nullable = false)
    private LocalDateTime checkedAt;
}
