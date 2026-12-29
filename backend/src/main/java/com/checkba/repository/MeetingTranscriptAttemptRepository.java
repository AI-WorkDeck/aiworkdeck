// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.MeetingTranscriptAttempt;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Each change applies only while its attempt is still the recording's current one, so a late thread or receipt
 * cannot touch a newer attempt. A return of 0 means it did not apply and the caller must not go on.
 */
public interface MeetingTranscriptAttemptRepository extends JpaRepository<MeetingTranscriptAttempt, Long> {
    String CURRENT = " and exists (select m.id from MeetingRecording m where m.id=a.meetingId and m.attemptId=a.attemptId"
            + " and m.status='TRANSCRIBING')";

    Optional<MeetingTranscriptAttempt> findByAttemptId(String attemptId);
    List<MeetingTranscriptAttempt> findByMeetingIdOrderById(Long meetingId);

    /** Fix the exact names before contacting the provider. They are still not marked as used. */
    @Transactional @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update MeetingTranscriptAttempt a set a.termsJson=:terms, a.noticeVersion=:notice, a.sourceRulesVersion=:rules"
            + " where a.attemptId=:id and a.delivery='NOT_SENT' and a.termsJson='[]'" + CURRENT)
    int freezeTerms(@Param("id") String attemptId, @Param("terms") String termsJson,
                    @Param("notice") String noticeVersion, @Param("rules") String sourceRulesVersion);

    /** Must commit before the request goes out: a crash after this point must not read as "nothing was sent". */
    @Transactional @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update MeetingTranscriptAttempt a set a.delivery='UNCONFIRMED', a.unusedReason=null, a.deliveredAt=:at"
            + " where a.attemptId=:id and a.delivery='NOT_SENT' and a.termsJson<>'[]'" + CURRENT)
    int markSending(@Param("id") String attemptId, @Param("at") Instant at);

    /** Only on the provider's explicit acceptance of the names. */
    @Transactional @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update MeetingTranscriptAttempt a set a.delivery='ACCEPTED' where a.attemptId=:id and a.delivery='UNCONFIRMED'" + CURRENT)
    int markAccepted(@Param("id") String attemptId);

    @Transactional @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update MeetingTranscriptAttempt a set a.unusedReason=:reason where a.attemptId=:id and a.delivery='NOT_SENT'" + CURRENT)
    int markUnused(@Param("id") String attemptId, @Param("reason") String reason);
}
