// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ExtractionRun;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface ExtractionRunRepository extends JpaRepository<ExtractionRun, String> {
    List<ExtractionRun> findByStatusIn(Collection<String> statuses);

    List<ExtractionRun> findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(String pluginId, Long projectId, String tableRef);

    List<ExtractionRun> findByPluginIdAndProjectIdAndTableRef(String pluginId, Long projectId, String tableRef);

    long countByUserIdAndStatusIn(Long userId, Collection<String> statuses);
}
