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
}
