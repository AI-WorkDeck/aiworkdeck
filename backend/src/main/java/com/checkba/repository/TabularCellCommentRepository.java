// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.TabularCellComment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Repository
public interface TabularCellCommentRepository extends JpaRepository<TabularCellComment, String> {

    List<TabularCellComment> findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtAsc(
            String pluginId, Long projectId, String tableRef);

    List<TabularCellComment> findByPluginIdAndProjectIdAndTableRefAndFileIdAndColumnIdOrderByCreatedAtAsc(
            String pluginId, Long projectId, String tableRef, Long fileId, String columnId);

    @Modifying
    @Transactional
    @Query("delete from TabularCellComment c where c.pluginId = :pluginId and c.projectId = :projectId and c.tableRef = :tableRef")
    int deleteTable(@Param("pluginId") String pluginId, @Param("projectId") Long projectId, @Param("tableRef") String tableRef);
}
