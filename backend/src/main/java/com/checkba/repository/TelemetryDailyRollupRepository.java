// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.TelemetryDailyRollup;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Repository
public interface TelemetryDailyRollupRepository extends JpaRepository<TelemetryDailyRollup, Long> {

    Optional<TelemetryDailyRollup> findBySiteAndDate(String site, LocalDate date);

    List<TelemetryDailyRollup> findBySiteAndUploadedFalseAndDateAfter(String site, LocalDate after);

    /** 过了补传窗口、再也不会发出的。 */
    @org.springframework.transaction.annotation.Transactional
    void deleteByUploadedFalseAndDateBefore(LocalDate before);
}
