// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.TencentMeetingDeletion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface TencentMeetingDeletionRepository extends JpaRepository<TencentMeetingDeletion, Long> {
    List<TencentMeetingDeletion> findByUserId(Long userId);

    boolean existsByUserIdAndRecordFileId(Long userId, String recordFileId);

    void deleteByUserIdAndRecordFileId(Long userId, String recordFileId);
}
