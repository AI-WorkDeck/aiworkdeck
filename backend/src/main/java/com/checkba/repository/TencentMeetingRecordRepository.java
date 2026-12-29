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

    boolean existsByProjectId(Long projectId);

    Optional<TencentMeetingRecord> findByRecordFileId(String recordFileId);

    /** 同一场录制每位参会人各有一行；历史上并发同步可能留下重复行，取本人最早一条，避免 IncorrectResultSizeDataAccessException。 */
    Optional<TencentMeetingRecord> findFirstByUserIdAndRecordFileIdOrderByIdAsc(Long userId, String recordFileId);

    /** 库里现在的案卷（不读实体缓存）：空列表 = 这一行没了，[null] = 没归案卷。 */
    @org.springframework.data.jpa.repository.Query("select r.projectId from TencentMeetingRecord r where r.id = :id")
    List<Long> projectIdOf(Long id);

    /** 空 = 这一行已经随案卷删掉。 */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select r from TencentMeetingRecord r where r.id = :id")
    Optional<TencentMeetingRecord> lockById(Long id);

    Optional<TencentMeetingRecord> findByMeetingIdAndRecordFileId(String meetingId, String recordFileId);

    List<TencentMeetingRecord> findByUserIdAndSubjectContainingIgnoreCaseOrderByStartTimeDesc(Long userId, String keyword);

    List<TencentMeetingRecord> findByProjectIdAndSubjectContainingIgnoreCaseOrderByStartTimeDesc(Long projectId, String keyword);
}
