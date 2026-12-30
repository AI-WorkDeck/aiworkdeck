// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDate;

/**
 * How many phones still upload without a permit (dev-board#484), which decides when uploads without one can be refused.
 * Numbers per day only: no account, no device, no file.
 */
@Entity
@Table(name = "mobile_upload_count",
        uniqueConstraints = @UniqueConstraint(columnNames = {"count_date", "platform", "with_permit"}))
@Data
public class MobileUploadCount {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "count_date", nullable = false)
    private LocalDate date;

    /** ios, android, miniprogram, office or other; told from the request, so it is an estimate. */
    @Column(nullable = false, length = 16)
    private String platform;

    @Column(name = "with_permit", nullable = false)
    private boolean withPermit;

    @Column(nullable = false)
    private long uploads;

    /** Different accounts on this platform that day; counted again after a restart, so never too low. */
    @Column(nullable = false)
    private long accounts;
}
