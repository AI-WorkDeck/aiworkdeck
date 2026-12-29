// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.TencentMeetingRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface TencentMeetingRecordRepository extends JpaRepository<TencentMeetingRecord, Long> {

    List<TencentMeetingRecord> findByUserIdOrderByStartTimeDesc(Long userId);

    List<TencentMeetingRecord> findByProjectIdOrderByStartTimeDesc(Long projectId);

    Optional<TencentMeetingRecord> findByRecordFileId(String recordFileId);

    /** 历史上并发同步可能留下同 recordFileId 的重复行，取最早一条，避免 IncorrectResultSizeDataAccessException。 */
    Optional<TencentMeetingRecord> findFirstByRecordFileIdOrderByIdAsc(String recordFileId);

    /** 空 = 这一行已经随案卷删掉。 */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select r from TencentMeetingRecord r where r.id = :id")
    Optional<TencentMeetingRecord> lockById(Long id);

    Optional<TencentMeetingRecord> findByMeetingIdAndRecordFileId(String meetingId, String recordFileId);

    List<TencentMeetingRecord> findByUserIdAndSubjectContainingIgnoreCaseOrderByStartTimeDesc(Long userId, String keyword);

    List<TencentMeetingRecord> findByProjectIdAndSubjectContainingIgnoreCaseOrderByStartTimeDesc(Long projectId, String keyword);
}
