// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ExtractionRunColumn;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface ExtractionRunColumnRepository extends JpaRepository<ExtractionRunColumn, Long> {
    List<ExtractionRunColumn> findByRunIdOrderByPositionAsc(String runId);

    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("delete from ExtractionRunColumn c where c.runId in :runIds")
    int deleteByRunIdIn(@Param("runIds") Collection<String> runIds);
}
