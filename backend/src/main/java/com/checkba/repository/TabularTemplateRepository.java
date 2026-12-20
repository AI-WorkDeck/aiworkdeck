// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.TabularTemplate;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface TabularTemplateRepository extends JpaRepository<TabularTemplate, String> {

    List<TabularTemplate> findByPluginIdAndProjectIdOrderByUpdatedAtDesc(String pluginId, Long projectId);

    List<TabularTemplate> findByPluginIdAndScopeAndProjectIdInOrderByUpdatedAtDesc(
            String pluginId, String scope, Collection<Long> projectIds);

    List<TabularTemplate> findByPluginIdAndScopeAndCreatedByOrderByUpdatedAtDesc(
            String pluginId, String scope, Long createdBy);

    long countByPluginIdAndProjectId(String pluginId, Long projectId);
}
