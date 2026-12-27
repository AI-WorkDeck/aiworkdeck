// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.RememberedAiMark;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface RememberedAiMarkRepository extends JpaRepository<RememberedAiMark, Long> {
    List<RememberedAiMark> findByProjectId(Long projectId);

    List<RememberedAiMark> findByProjectIdAndFileUidIsNull(Long projectId);

    List<RememberedAiMark> findByProjectIdAndFileUidIsNotNull(Long projectId);

    List<RememberedAiMark> findByFileUidIsNotNull();

    boolean existsByFileUid(String fileUid);
}
