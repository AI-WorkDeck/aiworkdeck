// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.PluginDoc;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface PluginDocRepository extends JpaRepository<PluginDoc, String> {
    List<PluginDoc> findByPluginIdAndProjectIdOrderByCreatedAtAsc(String pluginId, Long projectId);

    long countByPluginIdAndProjectId(String pluginId, Long projectId);

    @Query("select coalesce(sum(d.sizeChars), 0) from PluginDoc d where d.pluginId = :pluginId and d.projectId = :projectId")
    long sumSizeChars(@Param("pluginId") String pluginId, @Param("projectId") Long projectId);

    /** 标量查询绕过 JPA 一级实体缓存，供分页一致性校验读取数据库实时版本（dev-board#2572 P1-9）。 */
    @Query("select d.version from PluginDoc d where d.id = :id")
    Long findLiveVersionById(@Param("id") String id);

    /** 标量查询绕过 JPA 一级实体缓存，供分页一致性校验读取数据库实时条目数（dev-board#2572 P1-9）。 */
    @Query("select d.entryCount from PluginDoc d where d.id = :id")
    Integer findLiveEntryCountById(@Param("id") String id);
}
