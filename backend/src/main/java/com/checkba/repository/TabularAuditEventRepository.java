// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.TabularAuditEvent;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Repository
public interface TabularAuditEventRepository extends JpaRepository<TabularAuditEvent, String> {

    @Query("select e from TabularAuditEvent e where e.pluginId = :pluginId and e.projectId = :projectId "
            + "and e.tableRef = :tableRef and e.fileId = :fileId "
            + "and (e.columnId = :columnId or e.columnId is null) "
            + "order by e.createdAt desc, e.id desc")
    List<TabularAuditEvent> findCellTimeline(@Param("pluginId") String pluginId,
                                             @Param("projectId") Long projectId,
                                             @Param("tableRef") String tableRef,
                                             @Param("fileId") Long fileId,
                                             @Param("columnId") String columnId,
                                             Pageable pageable);

    @Query("select e from TabularAuditEvent e where e.pluginId = :pluginId and e.projectId = :projectId "
            + "and e.tableRef = :tableRef order by e.createdAt desc, e.id desc")
    List<TabularAuditEvent> findTableTimeline(@Param("pluginId") String pluginId,
                                              @Param("projectId") Long projectId,
                                              @Param("tableRef") String tableRef,
                                              Pageable pageable);

    @Modifying
    @Transactional
    @Query("update TabularAuditEvent e set e.archivedAt = :at, e.archivedBy = :actor "
            + "where e.pluginId = :pluginId and e.projectId = :projectId and e.tableRef = :tableRef and e.archivedAt is null")
    int archiveTable(@Param("pluginId") String pluginId, @Param("projectId") Long projectId,
            @Param("tableRef") String tableRef, @Param("at") java.time.LocalDateTime at, @Param("actor") Long actor);

    @Query("select e from TabularAuditEvent e where e.pluginId = :pluginId and e.projectId = :projectId "
            + "and e.tableRef = :tableRef and (:after is null or e.id < :after) "
            + "and (:fileId is null or e.fileId = :fileId) "
            + "and (:columnId is null or e.columnId = :columnId or e.columnId is null) order by e.id desc")
    List<TabularAuditEvent> pageTimeline(@Param("pluginId") String pluginId, @Param("projectId") Long projectId,
            @Param("tableRef") String tableRef, @Param("fileId") Long fileId, @Param("columnId") String columnId,
            @Param("after") String after, Pageable page);
}
