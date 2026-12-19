// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ExtractionFile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface ExtractionFileRepository extends JpaRepository<ExtractionFile, Long> {
    List<ExtractionFile> findByRunIdOrderByIdAsc(String runId);

    List<ExtractionFile> findByRunIdIn(Collection<String> runIds);

    Optional<ExtractionFile> findByRunIdAndFileId(String runId, Long fileId);

    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("delete from ExtractionFile f where f.runId in :runIds")
    int deleteByRunIdIn(@Param("runIds") Collection<String> runIds);
}
