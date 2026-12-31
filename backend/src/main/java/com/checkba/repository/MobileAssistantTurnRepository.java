// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;
import com.checkba.model.entity.MobileAssistantTurn;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;

public interface MobileAssistantTurnRepository extends JpaRepository<MobileAssistantTurn,Long> {
    Optional<MobileAssistantTurn> findByUserIdAndRequestId(Long userId,String requestId);
    List<MobileAssistantTurn> findByUserIdAndConversationIdOrderByCreatedAtAscIdAsc(Long userId,String conversationId);
    List<MobileAssistantTurn> findTop20ByUserIdAndConversationIdOrderByCreatedAtDesc(Long userId,String conversationId);
    List<MobileAssistantTurn> findByUserIdAndStatus(Long userId,String status);
    /** Plain values, so that nothing stays in the persistence context of the web request. */
    interface Asked { String getRequestId(); String getConversationId(); String getQuestion(); String getStatus(); java.time.Instant getCreatedAt(); }
    <T> Optional<T> findByUserIdAndRequestId(Long userId,String requestId,Class<T> type);
    <T> List<T> findByUserIdAndStatus(Long userId,String status,Class<T> type);
    long countByUserIdAndCreatedAtAfter(Long userId,java.time.Instant since);
    void deleteByUserId(Long userId);
    interface AttemptState { String getStatus(); long getAttemptRevision(); }
    @org.springframework.data.jpa.repository.Query("select t.status as status,t.attemptRevision as attemptRevision from MobileAssistantTurn t where t.id=:id")
    Optional<AttemptState> attemptState(@org.springframework.data.repository.query.Param("id") Long id);
}
