// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ExtractionRun;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

@Repository
public interface ExtractionRunRepository extends JpaRepository<ExtractionRun, String> {
    List<ExtractionRun> findByStatusIn(Collection<String> statuses);

    List<ExtractionRun> findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(String pluginId, Long projectId, String tableRef);

    List<ExtractionRun> findByPluginIdAndProjectIdAndTableRef(String pluginId, Long projectId, String tableRef);

    long countByUserIdAndStatusIn(Long userId, Collection<String> statuses);

    /** 只写结算额，且只在运行仍是读到的那个终态时（不整实体保存，免得把刚「继续」的运行写回终态）。 */
    @Modifying
    @Transactional
    @Query("update ExtractionRun r set r.settledCents = :cents where r.id = :id and r.settledCents is null "
            + "and r.status = :status and r.finishedAt = :finishedAt")
    int saveSettledCents(@Param("id") String id, @Param("cents") BigDecimal cents, @Param("status") String status,
                         @Param("finishedAt") LocalDateTime finishedAt);
}
