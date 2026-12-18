// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ExtractionCell;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface ExtractionCellRepository extends JpaRepository<ExtractionCell, Long> {
    @Query("select c from ExtractionCell c where c.pluginId = :pluginId and c.projectId = :projectId "
            + "and c.tableRef = :tableRef and c.seq > :sinceSeq order by c.seq asc")
    List<ExtractionCell> since(@Param("pluginId") String pluginId, @Param("projectId") Long projectId,
                               @Param("tableRef") String tableRef, @Param("sinceSeq") long sinceSeq, Pageable pageable);

    List<ExtractionCell> findByPluginIdAndProjectIdAndTableRefAndFileIdIn(String pluginId, Long projectId, String tableRef,
                                                                           Collection<Long> fileIds);

    List<ExtractionCell> findByPluginIdAndProjectIdAndTableRef(String pluginId, Long projectId, String tableRef);

    List<ExtractionCell> findByPluginIdAndProjectIdAndTableRefAndRunId(String pluginId, Long projectId, String tableRef, String runId);

    @Query("select coalesce(max(c.seq), 0) from ExtractionCell c where c.pluginId = :pluginId and c.projectId = :projectId and c.tableRef = :tableRef")
    long maxSeq(@Param("pluginId") String pluginId, @Param("projectId") Long projectId, @Param("tableRef") String tableRef);

    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("delete from ExtractionCell c where c.pluginId = :pluginId and c.projectId = :projectId and c.tableRef = :tableRef")
    int deleteTable(@Param("pluginId") String pluginId, @Param("projectId") Long projectId, @Param("tableRef") String tableRef);
}
