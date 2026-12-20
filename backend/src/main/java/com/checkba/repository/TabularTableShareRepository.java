// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.TabularTableShare;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface TabularTableShareRepository extends JpaRepository<TabularTableShare, String> {

    Optional<TabularTableShare> findByTokenHash(String tokenHash);

    List<TabularTableShare> findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(
            String pluginId, Long projectId, String tableRef);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update TabularTableShare s set s.accessCount = s.accessCount + 1, s.lastAccessedAt = :now "
            + "where s.id = :id and s.revokedAt is null and (s.expiresAt is null or s.expiresAt >= :now)")
    int incrementAccessIfActive(@Param("id") String id, @Param("now") java.time.LocalDateTime now);

    @Modifying
    @Transactional
    @Query("delete from TabularTableShare s where s.pluginId = :pluginId and s.projectId = :projectId and s.tableRef = :tableRef")
    int deleteTable(@Param("pluginId") String pluginId, @Param("projectId") Long projectId, @Param("tableRef") String tableRef);
}
