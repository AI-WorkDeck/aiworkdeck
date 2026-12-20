// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.TabularBatchSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface TabularBatchSnapshotRepository extends JpaRepository<TabularBatchSnapshot, String> {

    Optional<TabularBatchSnapshot> findByIdAndPluginIdAndProjectIdAndTableId(
            String id, String pluginId, Long projectId, String tableId);

    List<TabularBatchSnapshot> findTop10ByPluginIdAndProjectIdAndTableIdOrderByCreatedAtDesc(
            String pluginId, Long projectId, String tableId);

    @Modifying
    @Transactional
    @Query("delete from TabularBatchSnapshot s where s.pluginId = :pluginId and s.projectId = :projectId and s.tableId = :tableId")
    int deleteByTable(@Param("pluginId") String pluginId, @Param("projectId") Long projectId, @Param("tableId") String tableId);
}
