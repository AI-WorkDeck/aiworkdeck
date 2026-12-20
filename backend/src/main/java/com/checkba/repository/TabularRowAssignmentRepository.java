// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.TabularRowAssignment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface TabularRowAssignmentRepository extends JpaRepository<TabularRowAssignment, Long> {

    List<TabularRowAssignment> findByPluginIdAndProjectIdAndTableRef(String pluginId, Long projectId, String tableRef);

    List<TabularRowAssignment> findByPluginIdAndProjectIdAndTableRefAndFileIdIn(
            String pluginId, Long projectId, String tableRef, Collection<Long> fileIds);

    Optional<TabularRowAssignment> findByPluginIdAndProjectIdAndTableRefAndFileId(
            String pluginId, Long projectId, String tableRef, Long fileId);

    @Modifying
    @Transactional
    @Query("delete from TabularRowAssignment a where a.pluginId = :pluginId and a.projectId = :projectId and a.tableRef = :tableRef")
    int deleteTable(@Param("pluginId") String pluginId, @Param("projectId") Long projectId, @Param("tableRef") String tableRef);
}
