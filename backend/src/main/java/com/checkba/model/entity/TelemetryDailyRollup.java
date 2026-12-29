// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 埋点日聚合（每站点每日一条，只发往该站点）。旧表 telemetry_daily_rollup 每日只容一条、也不知道数据属于哪个站点，
 * 不再读写。payload 即上报负载 JSON（设计 §5.5），
 * uploaded 标记支撑「失败静默、下轮补传」（最多回溯 30 天）。
 */
@Getter
@Setter
@Entity
@Table(name = "telemetry_site_rollup", uniqueConstraints = {
        @UniqueConstraint(name = "uk_telemetry_site_rollup", columnNames = {"site", "rollup_date"})
})
public class TelemetryDailyRollup {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "rollup_date", nullable = false)
    private LocalDate date;

    @Column(length = 32, nullable = false)
    private String site;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String payload;

    @Column(nullable = false)
    private boolean uploaded = false;

    @Column(name = "uploaded_at")
    private Instant uploadedAt;
}
